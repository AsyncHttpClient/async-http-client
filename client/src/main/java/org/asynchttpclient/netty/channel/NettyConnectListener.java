/*
 *    Copyright (c) 2014-2024 AsyncHttpClient Project. All rights reserved.
 *
 *    Licensed under the Apache License, Version 2.0 (the "License");
 *    you may not use this file except in compliance with the License.
 *    You may obtain a copy of the License at
 *
 *        http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS,
 *    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *    See the License for the specific language governing permissions and
 *    limitations under the License.
 */
package org.asynchttpclient.netty.channel;

import io.netty.channel.Channel;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.SslHandler;
import org.asynchttpclient.AsyncHandler;
import org.asynchttpclient.Request;
import org.asynchttpclient.netty.NettyResponseFuture;
import org.asynchttpclient.netty.SimpleFutureListener;
import org.asynchttpclient.netty.future.StackTraceInspector;
import org.asynchttpclient.netty.request.NettyRequestSender;
import org.asynchttpclient.netty.timeout.TimeoutsHolder;
import org.asynchttpclient.proxy.ProxyServer;
import org.asynchttpclient.proxy.ProxyType;
import org.asynchttpclient.uri.Uri;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.ProtocolException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Non Blocking connect.
 */
public final class NettyConnectListener<T> {

    private static final Logger LOGGER = LoggerFactory.getLogger(NettyConnectListener.class);

    private final NettyRequestSender requestSender;
    private final NettyResponseFuture<T> future;
    private final ChannelManager channelManager;
    private final @Nullable ConnectionSemaphore connectionSemaphore;
    // Shared by the addresses one connect fails over, but only the one that connects reaches writeRequest.
    private volatile boolean requestWritten;

    public NettyConnectListener(NettyResponseFuture<T> future, NettyRequestSender requestSender, ChannelManager channelManager, ConnectionSemaphore connectionSemaphore) {
        this.future = future;
        this.requestSender = requestSender;
        this.channelManager = channelManager;
        this.connectionSemaphore = connectionSemaphore;
    }

    private boolean futureIsAlreadyCompleted(Channel channel) {
        // Use isDone() (covers cancel + abort + done) rather than isCancelled() alone:
        // abort() and done() set isDone but not isCancelled, so a future that has been
        // aborted (e.g. by a request timeout) would otherwise slip past this check.
        if (future.isDone()) {
            Channels.silentlyCloseChannel(channel);
            return true;
        }
        return false;
    }

    private void writeRequest(Channel channel) {
        if (futureIsAlreadyCompleted(channel)) {
            return;
        }

        if (LOGGER.isDebugEnabled()) {
            HttpRequest httpRequest = future.getNettyRequest().getHttpRequest();
            LOGGER.debug("Using new Channel '{}' for '{}' to '{}'", channel, httpRequest.method(), httpRequest.uri());
        }

        // Publishing the future on the channel is deliberately deferred to here, unlike attachChannel which
        // runs before the handshake: it arms AsyncHttpClientHandler.channelInactive, whose
        // handleUnexpectedClosedChannel would race NettyConnectListener.onFailure to retry the same connect
        // failure twice if a mid-handshake close could reach it.
        Channels.setAttribute(channel, future);

        channelManager.registerOpenChannel(channel);
        requestWritten = true;
        requestSender.writeRequest(future, channel);
    }

    public void onSuccess(Channel channel, InetSocketAddress remoteAddress) {
        // The permit must be owned by the channel from the moment it leaves the future: takePartitionKeyLock()
        // is a getAndSet(null), so abort() can no longer return it, and everything below can abandon this
        // channel without being able to reach the token -- a failed or timed-out TLS handshake, a crashing
        // AsyncHandler callback, a connect retry (issue #2189). The HTTP/2 branches release it earlier and
        // leave this listener a no-op. The listener captures no enclosing instance, so it does not pin this
        // request's object graph for the lifetime of a long-lived (HTTP/2) connection.
        final ConnectionSemaphore semaphore = connectionSemaphore;
        final Object partitionKeyLock = semaphore != null ? future.takePartitionKeyLock() : null;
        final @Nullable AtomicReference<Object> permit = partitionKeyLock != null ? new AtomicReference<>(partitionKeyLock) : null;
        if (partitionKeyLock != null) {
            // Also reachable from the channel, so an abort can return the permit before it tells the handler.
            Channels.setPermitRelease(channel, () -> releasePermitOnce(semaphore, permit));
            channel.closeFuture().addListener(f -> releasePermitOnce(semaphore, permit));
        }

        Channels.setActiveToken(channel);

        if (futureIsAlreadyCompleted(channel)) {
            releasePermitOnce(semaphore, permit);
            return;
        }

        TimeoutsHolder timeoutsHolder = future.getTimeoutsHolder();
        if (timeoutsHolder == null) {
            // The future is being terminated concurrently: cancelTimeouts() has nulled the
            // holder but the isDone flag may not yet be visible on this thread. Per JMM,
            // observing one volatile write does not require observing later ones, so the
            // futureIsAlreadyCompleted check above can pass while the holder is already null.
            // Drop this connection rather than NPE-ing on setResolvedRemoteAddress below.
            Channels.silentlyCloseChannel(channel);
            releasePermitOnce(semaphore, permit);
            return;
        }

        // Publish the channel before the (possibly long) TLS handshake. Until this runs future.channel() is
        // null, and NettyRequestSender.abort only closes a non-null channel -- so a request timeout firing
        // mid-handshake could not close the socket, stranding it until handshakeTimeout (issue #2189).
        future.attachChannel(channel, false);

        // The timeouts were armed before there was a channel to arm them on; hand them the one the exchange
        // ended up with. This listener runs on that channel's own loop, so the move needs no wakeup, and from
        // here on an expiry runs on the thread that would have to close the socket.
        timeoutsHolder.rehomeOn(channel.eventLoop());

        Request request = future.getTargetRequest();
        Uri uri = request.getUri();
        // don't set a null resolved address - if the remoteAddress is null we keep
        // the previously scheduled (possibly unresolved) address to avoid NPEs in
        // timeout logging and keep useful diagnostic information
        if (remoteAddress != null) {
            timeoutsHolder.setResolvedRemoteAddress(remoteAddress);
            // In ROUND_ROBIN mode the connector may have failed over from the initially selected IP to a
            // later one; re-pin the pool/HTTP-2 partition key to the IP we actually connected to so reuse
            // stays correct. No-op in DEFAULT mode.
            future.repinRoundRobinAddress(remoteAddress.getAddress());
        }
        ProxyServer proxyServer = future.getProxyServer();

        // For HTTPS proxies, establish SSL connection to the proxy server first
        if (proxyServer != null && ProxyType.HTTPS.equals(proxyServer.getProxyType())) {
            SslHandler sslHandler;
            try {
                // This hop ends at the proxy, and everything written on it is HTTP/1.1: a CONNECT, or an
                // absolute-URI request for a cleartext target. Advertise only http/1.1, otherwise an
                // h2-capable proxy selects h2 and then drops the connection on our HTTP/1.1 bytes. The hop
                // to the origin is set up after CONNECT succeeds and may still negotiate h2.
                sslHandler = channelManager.addSslHandler(channel.pipeline(),
                    Uri.create("https://" + proxyServer.getHost() + ":" + proxyServer.getSecuredPort()),
                    null, false, false);
            } catch (Exception sslError) {
                onFailure(channel, sslError);
                return;
            }

            final AsyncHandler<?> asyncHandler = future.getAsyncHandler();

            try {
                asyncHandler.onTlsHandshakeAttempt();
            } catch (Exception e) {
                LOGGER.error("onTlsHandshakeAttempt crashed", e);
                onFailure(channel, e);
                return;
            }

            sslHandler.handshakeFuture().addListener(new SimpleFutureListener<Channel>() {
                @Override
                protected void onSuccess(Channel value) {
                    try {
                        asyncHandler.onTlsHandshakeSuccess(sslHandler.engine().getSession());
                    } catch (Exception e) {
                        LOGGER.error("onTlsHandshakeSuccess crashed", e);
                        NettyConnectListener.this.onFailure(channel, e);
                        return;
                    }
                    // The default engine advertises only http/1.1 here, so a conformant proxy cannot have
                    // selected h2. An engine that still offers it can get it, and the proxy would then reject
                    // our HTTP/1.1 bytes: fail now with the reason rather than with a bare "Remotely closed".
                    // Not retried, since a new connection would select h2 again.
                    if (ApplicationProtocolNames.HTTP_2.equals(sslHandler.applicationProtocol())) {
                        Channels.silentlyCloseChannel(channel);
                        abort(new ProtocolException("HTTPS proxy " + proxyServer.getHost() + ':'
                                + proxyServer.getSecuredPort() + " selected h2, but AsyncHttpClient speaks only "
                                + "HTTP/1.1 to a proxy. A user-supplied SslContext offers the same protocols on every "
                                + "connection; to keep h2 to origins, use an SslEngineFactory that offers only "
                                + "http/1.1 when http2Allowed is false."));
                        return;
                    }
                    // After SSL handshake to proxy, continue with normal proxy request
                    writeRequest(channel);
                }

                @Override
                protected void onFailure(Throwable cause) {
                    try {
                        asyncHandler.onTlsHandshakeFailure(cause);
                    } catch (Exception e) {
                        LOGGER.error("onTlsHandshakeFailure crashed", e);
                        NettyConnectListener.this.onFailure(channel, e);
                        return;
                    }
                    NettyConnectListener.this.onFailure(channel, cause);
                }
            });

        // in case of proxy tunneling, we'll add the SslHandler later, after the CONNECT request
        } else if ((proxyServer == null || proxyServer.getProxyType().isSocks()) && uri.isSecured()) {
            SslHandler sslHandler;
            try {
                sslHandler = channelManager.addSslHandler(channel.pipeline(), uri, request.getVirtualHost(), proxyServer != null,
                        !PrincipalScopedPartitionKey.anyHopAuthenticatesTheConnection(future));
            } catch (Exception sslError) {
                onFailure(channel, sslError);
                return;
            }

            final AsyncHandler<?> asyncHandler = future.getAsyncHandler();

            try {
                asyncHandler.onTlsHandshakeAttempt();
            } catch (Exception e) {
                LOGGER.error("onTlsHandshakeAttempt crashed", e);
                onFailure(channel, e);
                return;
            }

            sslHandler.handshakeFuture().addListener(new SimpleFutureListener<Channel>() {
                @Override
                protected void onSuccess(Channel value) {
                    try {
                        asyncHandler.onTlsHandshakeSuccess(sslHandler.engine().getSession());
                    } catch (Exception e) {
                        LOGGER.error("onTlsHandshakeSuccess crashed", e);
                        NettyConnectListener.this.onFailure(channel, e);
                        return;
                    }
                    // Detect ALPN-negotiated protocol and upgrade pipeline to HTTP/2 if "h2" was selected.
                    // WebSocket is excluded: AsyncHttpClient does not implement RFC 8441 (WebSocket over
                    // HTTP/2), so a wss:// request must stay on HTTP/1.1. The WebSocket SSL engine advertises
                    // only http/1.1 (DefaultSslEngineFactory), so a conformant server will not select h2 here;
                    // this guard is the backstop for a custom SslEngineFactory that still advertises h2.
                    // Without it, the WebSocket handshake would be written as a plain HTTP/2 request and the
                    // broken connection pooled in the H2 registry, mis-routing later wss:// requests. See #2160.
                    String alpnProtocol = sslHandler.applicationProtocol();
                    boolean http2Negotiated = ApplicationProtocolNames.HTTP_2.equals(alpnProtocol);
                    if (http2Negotiated && uri.isWebSocket()) {
                        LOGGER.warn("Server negotiated HTTP/2 for WebSocket request to {}; WebSocket over HTTP/2 "
                                + "(RFC 8441) is not supported, continuing on HTTP/1.1", uri.toUrlWithoutUserInfo());
                    }
                    if (http2Negotiated && !uri.isWebSocket()) {
                        try {
                            channelManager.upgradePipelineToHttp2(channel.pipeline());
                        } catch (Exception upgradeError) {
                            // This runs inside a future listener, which logs and discards anything thrown.
                            // Fail the connection instead, or the request waits for its timeout.
                            NettyConnectListener.this.onFailure(channel, upgradeError);
                            return;
                        }
                        registerHttp2AndManageSemaphore(channel, semaphore, permit);
                    }
                    if (!http2Negotiated && !uri.isWebSocket() && channelManager.isHttp2Enabled()) {
                        // We offered h2 and did not get it, so this connection will never register HTTP/2
                        // and a request already waiting for one would wait out its connect timeout. No ALPN
                        // at all counts the same: RFC 9113 section 3.2 requires it for h2 over TLS.
                        channelManager.http2Unavailable(future.getPartitionKey());
                    }
                    writeRequest(channel);
                }

                @Override
                protected void onFailure(Throwable cause) {
                    try {
                        asyncHandler.onTlsHandshakeFailure(cause);
                    } catch (Exception e) {
                        LOGGER.error("onTlsHandshakeFailure crashed", e);
                        NettyConnectListener.this.onFailure(channel, e);
                        return;
                    }
                    NettyConnectListener.this.onFailure(channel, cause);
                }
            });

        } else {
            // h2c (cleartext HTTP/2 prior knowledge): upgrade to HTTP/2 without TLS. WebSocket (ws://) is
            // excluded for the same RFC 8441 reason as the TLS path above — it stays on HTTP/1.1.
            // Prior knowledge (RFC 9113 section 3.3) is about the immediate peer, but http2CleartextEnabled
            // states it for origins only, so it is acted on only when the origin is the peer of this socket.
            // With an HTTP proxy configured a cleartext target needs no CONNECT, so the request goes to the
            // proxy in absolute-URI form and the preface would be written at a peer this flag says nothing
            // about. A SOCKS proxy tunnels at the transport layer, so its peer is still the origin.
            boolean peerIsOrigin = proxyServer == null || proxyServer.getProxyType().isSocks();
            boolean h2c = peerIsOrigin && !uri.isSecured() && channelManager.isHttp2CleartextEnabled()
                    && !uri.isWebSocket();
            // Upgrading and then withholding it from the registry would only orphan the socket, and the
            // 401 retry needs the one that issued the challenge.
            boolean connectionAuth = PrincipalScopedPartitionKey.anyHopAuthenticatesTheConnection(future);
            if (h2c && connectionAuth) {
                // h2c is prior knowledge (RFC 9113 3.3): there is no negotiation to carry the refusal, so a
                // server that speaks only h2 sees an HTTP/1.1 request and answers with a preface mismatch.
                LOGGER.warn("Sending {} over HTTP/1.1 instead of h2c: its login authenticates the connection. "
                        + "Disable http2Cleartext for this client if the server speaks only HTTP/2.", uri);
            }
            if (h2c && !connectionAuth) {
                try {
                    channelManager.upgradePipelineToHttp2(channel.pipeline());
                } catch (Exception upgradeError) {
                    onFailure(channel, upgradeError);
                    return;
                }
                registerHttp2AndManageSemaphore(channel, semaphore, permit);
            }
            writeRequest(channel);
        }
    }

    /**
     * Returns the per-host permit this connection holds, at most once. The channel closeFuture, the
     * early-exit paths and the HTTP/2 immediate release all race to call this; a double release would
     * push the semaphore above {@code maxConnectionsPerHost}, and an unmatched one can prematurely
     * prune a live entry from the per-host map.
     */
    private static void releasePermitOnce(@Nullable ConnectionSemaphore semaphore, @Nullable AtomicReference<Object> permit) {
        if (permit == null) {
            return;
        }
        Object partitionKeyLock = permit.getAndSet(null);
        if (partitionKeyLock != null && semaphore != null) {
            semaphore.releaseChannelLock(partitionKeyLock);
        }
    }

    /**
     * Registers the HTTP/2 connection in the channel manager's H2 registry, then decides how long to hold
     * the per-host connection permit.
     *
     * <p>{@link org.asynchttpclient.LoadBalance#DEFAULT} multiplexes a host onto a single connection, so the
     * permit is released immediately — holding it would needlessly block concurrent requests that all share
     * that one connection. {@link org.asynchttpclient.LoadBalance#ROUND_ROBIN} instead keeps one connection
     * per resolved IP, so the per-host permit is what bounds the number of live connections: it is held for
     * the connection's lifetime (as HTTP/1.1 does). Once {@code maxConnectionsPerHost} connections are live,
     * a further request fails to acquire a permit and multiplexes onto a sibling-IP connection via
     * {@link ChannelManager#pollHttp2SiblingConnection(Object)} rather than opening another (issue #2214).
     */
    private void registerHttp2AndManageSemaphore(Channel channel, @Nullable ConnectionSemaphore semaphore,
                                                 @Nullable AtomicReference<Object> permit) {
        // Register under the future's partition key so the H2 connection is found by the same key the
        // pool is polled with, including the IP-aware key used by LoadBalance.ROUND_ROBIN. Read the key
        // once: it is volatile (repinned on IP failover) and both uses below must agree.
        Object partitionKey = future.getPartitionKey();
        if (PrincipalScopedPartitionKey.anyHopAuthenticatesTheConnection(future)) {
            // Only reachable when a caller-supplied SslEngineFactory advertised h2 anyway. It cannot serve
            // HTTP/1.1 now, so let it close after this exchange; returning bare would strand the permit.
            Http2ConnectionState state = channel.attr(Http2ConnectionState.HTTP2_STATE_KEY).get();
            if (state != null) {
                state.markRedundant();
            }
            return;
        }
        if (!(partitionKey instanceof RoundRobinPartitionKey)) {
            // Free the permit BEFORE registering: registration wakes permit-starved waiters for this
            // host synchronously, and a waiter that cannot use this connection (it pinned a different
            // explicit address, or none) retries the permit in that wake. Releasing afterwards would
            // make that retry fail and strand it until connectTimeout even though the permit is free.
            releasePermitOnce(semaphore, permit);
        }
        channelManager.registerHttp2Connection(partitionKey, channel);
        if (partitionKey instanceof RoundRobinPartitionKey) {
            // The permit must be freed as soon as the connection stops serving new requests: on close, or
            // at drain start after GOAWAY (issue #2214). The closeFuture listener installed in onSuccess
            // covers close; this adds the drain hook. Both funnel through releasePermitOnce.
            Http2ConnectionState state = channel.attr(Http2ConnectionState.HTTP2_STATE_KEY).get();
            if (state != null) {
                state.setPermitRelease(() -> releasePermitOnce(semaphore, permit));
            }
        }
    }

    /**
     * Replays the request only while it is unwritten: replaying one that was already written would send it twice.
     */
    public void onFailure(Channel channel, Throwable cause) {

        // beware, channel can be null
        Channels.silentlyCloseChannel(channel);

        boolean canRetry = future.incrementRetryAndCheck();
        LOGGER.debug("Trying to recover from failing to connect channel {} with a retry value of {} ", channel, canRetry);
        if (canRetry//
                && !requestWritten
                && cause != null // FIXME when can we have a null cause?
                && (future.getChannelState() != ChannelState.NEW || StackTraceInspector.recoverOnNettyDisconnectException(cause))) {

            if (requestSender.retry(future)) {
                return;
            }
        }

        LOGGER.debug("Failed to recover from connect exception: {} with channel {}", cause, channel);
        abort(cause);
    }

    private void abort(Throwable cause) {
        String message = cause.getMessage() != null ? cause.getMessage() : future.getUri().getBaseUrl();
        ConnectException e = new ConnectException(message);
        e.initCause(cause);
        future.abort(e);
    }
}
