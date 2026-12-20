/*
 *    Copyright (c) 2015-2023 AsyncHttpClient Project. All rights reserved.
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
package org.asynchttpclient;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.handler.ssl.SslContext;
import io.netty.resolver.AddressResolverGroup;
import io.netty.util.HashedWheelTimer;
import io.netty.util.Timer;
import org.asynchttpclient.channel.ChannelPool;
import org.asynchttpclient.channel.KeepAliveStrategy;
import org.asynchttpclient.cookie.CookieStore;
import org.asynchttpclient.filter.IOExceptionFilter;
import org.asynchttpclient.filter.RequestFilter;
import org.asynchttpclient.filter.ResponseFilter;
import org.asynchttpclient.netty.EagerResponseBodyPart;
import org.asynchttpclient.netty.LazyResponseBodyPart;
import org.asynchttpclient.netty.channel.ConnectionSemaphoreFactory;
import org.asynchttpclient.proxy.ProxyServer;
import org.asynchttpclient.proxy.ProxyServerSelector;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadFactory;
import java.util.function.Consumer;

public interface AsyncHttpClientConfig {

    /**
     * @return the version of AHC
     */
    String getAhcVersion();

    /**
     * Return the name of {@link AsyncHttpClient}, which is used for thread naming and debugging.
     *
     * @return the name.
     */
    String getThreadPoolName();

    /**
     * Return the maximum number of connections an {@link AsyncHttpClient} can handle.
     *
     * @return the maximum number of connections an {@link AsyncHttpClient} can handle.
     */
    int getMaxConnections();

    /**
     * Return the maximum number of connections per hosts an {@link AsyncHttpClient} can handle.
     *
     * @return the maximum number of connections per host an {@link AsyncHttpClient} can handle.
     */
    int getMaxConnectionsPerHost();

    /**
     * Return the maximum duration in milliseconds an {@link AsyncHttpClient} can wait to acquire a free channel
     *
     * @return Return the maximum duration in milliseconds an {@link AsyncHttpClient} can wait to acquire a free channel
     */
    int getAcquireFreeChannelTimeout();


    /**
     * Return the maximum time an {@link AsyncHttpClient} can wait when connecting to a remote host
     *
     * @return the maximum time an {@link AsyncHttpClient} can wait when connecting to a remote host
     */
    Duration getConnectTimeout();

    /**
     * Return the maximum time an {@link AsyncHttpClient} can stay idle.
     *
     * @return the maximum time an {@link AsyncHttpClient} can stay idle.
     */
    Duration getReadTimeout();

    /**
     * Return the maximum time an {@link AsyncHttpClient} will keep connection in pool.
     *
     * @return the maximum time an {@link AsyncHttpClient} will keep connection in pool.
     */
    Duration getPooledConnectionIdleTimeout();

    /**
     * @return the period to clean the pool of dead and idle connections.
     */
    Duration getConnectionPoolCleanerPeriod();

    /**
     * Return the maximum time an {@link AsyncHttpClient} waits until the response is completed.
     * <p>
     * By default this bounds each attempt within an exchange rather than the exchange as a whole: a redirect, a
     * retry and an auth replay each start it again, so a chain of n hops may run for n times this value. Set
     * {@link #isUseAbsoluteRequestDeadline()} to bound the exchange instead.
     *
     * @return the maximum time an {@link AsyncHttpClient} waits until the response is completed.
     */
    Duration getRequestTimeout();

    /**
     * Whether request and read timeouts are armed on an event loop rather than on {@link #getNettyTimer()}.
     * <p>
     * The timer is a hashed wheel: it fires on the first tick at or after the deadline, so a deadline near or
     * below {@link #getHashedWheelTimerTickDuration()} is rounded up to it, and one thread carries every expiry
     * for the whole client. An event loop instead schedules by deadline and derives its own select timeout from
     * the nearest one, so nothing is rounded up, and the loops share the load rather than funnelling it through
     * a single thread. Both effects matter most to short deadlines, where a tick is a large fraction of the
     * budget and a burst of expiries has no headroom to absorb.
     * <p>
     * The cost is where the expiry runs. On the timer it runs on the timer thread; on an event loop it runs on
     * an I/O thread, and so does whatever the caller chained onto the response future, because that future is
     * completed from there. Blocking an I/O thread stalls every connection it serves, so a caller enabling this
     * should hand its own work off with {@code handleAsync} or an {@code AsyncHandler} that does the same.
     * That is why this is opt-in rather than the default.
     * <p>
     * The loop is always the one that owns the exchange's channel. Until there is a channel -- while an address
     * is being resolved and a connection made -- the timer carries the timeout, and the exchange moves it onto
     * the loop once the connection succeeds.
     * <p>
     * The connection-pool cleaner stays on the timer either way.
     *
     * @return {@code true} to arm request and read timeouts on an event loop
     */
    default boolean isUseEventLoopTimeouts() {
        return false;
    }

    /**
     * Whether {@link #getRequestTimeout()} is a deadline for the whole exchange rather than for each attempt
     * within it.
     * <p>
     * A redirect, a retry and an auth replay all continue the same exchange on the same response future, but
     * each builds its own timeout state. Anchoring the deadline on that state gives every hop a fresh budget,
     * which is why a five-redirect chain can legitimately take six times the configured timeout today. Enabling
     * this anchors it on when the exchange was submitted instead, so a later hop gets whatever is left and the
     * caller's total wait is bounded by the one value.
     * <p>
     * Off by default because turning it on shortens exchanges that rely on the per-attempt behaviour. A caller
     * working to an end-to-end budget wants it on; {@link Request#getUseAbsoluteRequestDeadline()} sets it for a
     * single request.
     * <p>
     * As with every option on this interface, the {@code org.asynchttpclient.useAbsoluteRequestDeadline}
     * property is read by {@link DefaultAsyncHttpClientConfig.Builder}, not here: an implementation of this
     * interface that does not override this method gets {@code false} whatever the property says.
     *
     * @return {@code true} to treat the request timeout as a deadline for the whole exchange
     */
    default boolean isUseAbsoluteRequestDeadline() {
        return false;
    }

    /**
     * Is HTTP redirect enabled
     *
     * @return true if enabled.
     */
    boolean isFollowRedirect();

    /**
     * Get the maximum number of HTTP redirect
     *
     * @return the maximum number of HTTP redirect
     */
    int getMaxRedirects();

    /**
     * Whether to refuse a redirect that leaves an {@code https} or {@code wss} exchange for an unsecured
     * scheme. The redirected request is never sent; the exchange fails with a
     * {@link org.asynchttpclient.handler.RedirectRefusedException}.
     * <p>
     * Applies to every hop, bodies or not, and is judged against the scheme of the request sent on that hop,
     * so a cleartext hop has no downgrade to refuse but a later secured one in the same exchange still does.
     * <p>
     * {@link org.asynchttpclient.Request#getRefuseSchemeDowngradeOnRedirect()} can refuse a hop this allows,
     * but cannot permit one this refuses. An implementation that wraps another configuration has to forward
     * this, or the operator's setting on the wrapped one is lost to the {@code false} default here.
     *
     * @return true to refuse such a hop, false to follow it
     */
    default boolean isRefuseSchemeDowngradeOnRedirect() {
        return false;
    }

    /**
     * Whether to refuse a redirect that would resend this request's content to a different origin. It applies
     * only to a hop that keeps the body and only when the request carries content, so a bodyless cross-origin
     * hop and a same-origin hop are untouched, while a {@code GET} carrying content is refused like any
     * other. Moving the same host onto TLS is exempt, keeping the port or moving between the two scheme
     * defaults. The exempted hop keeps the host, not the path: the target path and query are the server's
     * choice.
     * <p>
     * The hop is refused rather than stripped of its body, because a {@code PUT} arriving empty would
     * overwrite the target with nothing. Weigh that against what it blocks: an upload answered with a
     * redirect to another host stops working.
     * <p>
     * The hop is still not same-base, so credentials are stripped from it as they always were.
     * <p>
     * {@link org.asynchttpclient.Request#getRefuseCrossOriginBodyOnRedirect()} can refuse a hop this allows,
     * but cannot permit one this refuses. An implementation that wraps another configuration has to forward
     * this, or the operator's setting on the wrapped one is lost to the {@code false} default here.
     *
     * @return true to refuse such a hop, false to follow it
     */
    default boolean isRefuseCrossOriginBodyOnRedirect() {
        return false;
    }

    /**
     * Is the {@link ChannelPool} support enabled.
     *
     * @return true if keep-alive is enabled
     */
    boolean isKeepAlive();

    /**
     * Return the USER_AGENT header value
     *
     * @return the USER_AGENT header value
     */
    String getUserAgent();

    /**
     * Is HTTP compression enforced.
     *
     * @return true if compression is enforced
     */
    boolean isCompressionEnforced();

    /**
     * If automatic content decompression is enabled.
     *
     * @return true if content decompression is enabled
     */
    boolean isEnableAutomaticDecompression();

    /**
     * @return the maximum number of bytes a single HTTP/1.1 response body may decompress to before the
     *         exchange is failed. Guards against decompression-bomb responses — a tiny compressed body that
     *         inflates to gigabytes and can OOM the client (the limit is enforced transparently when
     *         automatic decompression is enabled). {@code 0} disables the limit. Defaults to 256 MiB.
     *         HTTP/2 has its own ceiling, see {@link #getHttp2MaxDecompressedResponseSize()}.
     */
    default long getMaxDecompressedResponseSize() {
        return 256L * 1024 * 1024;
    }

    /**
     * Return the {@link ThreadFactory} an {@link AsyncHttpClient} use for handling asynchronous response.
     *
     * @return the {@link ThreadFactory} an {@link AsyncHttpClient} use for handling asynchronous response. If no {@link ThreadFactory} has been explicitly
     * provided, this method will return {@code null}
     */
    @Nullable
    ThreadFactory getThreadFactory();

    /**
     * An instance of {@link ProxyServer} used by an {@link AsyncHttpClient}
     *
     * @return instance of {@link ProxyServer}
     */
    ProxyServerSelector getProxyServerSelector();

    /**
     * Return an instance of {@link SslContext} used for SSL connection.
     *
     * @return an instance of {@link SslContext} used for SSL connection.
     */
    @Nullable
    SslContext getSslContext();

    /**
     * Return the current {@link Realm}
     *
     * @return the current {@link Realm}
     */
    @Nullable
    Realm getRealm();

    /**
     * Return the list of {@link RequestFilter}
     *
     * @return Unmodifiable list of {@link RequestFilter}
     */
    List<RequestFilter> getRequestFilters();

    /**
     * Return the list of {@link ResponseFilter}
     *
     * @return Unmodifiable list of {@link ResponseFilter}
     */
    List<ResponseFilter> getResponseFilters();

    /**
     * Return the list of {@link IOException}
     *
     * @return Unmodifiable list of {@link IOException}
     */
    List<IOExceptionFilter> getIoExceptionFilters();

    /**
     * Return cookie store that is used to store and retrieve cookies
     *
     * @return {@link CookieStore} object
     */
    CookieStore getCookieStore();

    /**
     * Return the delay in milliseconds to evict expired cookies from {@linkplain CookieStore}
     *
     * @return the delay in milliseconds to evict expired cookies from {@linkplain CookieStore}
     */
    int expiredCookieEvictionDelay();

    /**
     * Return the number of time the library will retry when an {@link IOException} is throw by the remote server
     *
     * <p>A refused TCP connect is retried too. A connect timeout is not retried on the first attempt, but
     * once a request is being retried any failure is. Retries are immediate and re-resolve the host.
     *
     * @return the number of time the library will retry when an {@link IOException} is throw by the remote server
     */
    int getMaxRequestRetry();

    /**
     * @return how requests are dispatched to a host that resolves to several IP addresses; never {@code null}.
     * @see LoadBalance
     */
    default LoadBalance getLoadBalance() {
        return LoadBalance.DEFAULT;
    }

    /**
     * Whether a recently-failed IP is briefly deprioritized when ordering a host's resolved addresses for a
     * new connection. When enabled, a TCP connect failure to an address moves it to the back of the failover
     * order for {@link #getFailedIpCooldownPeriod()} (it is never dropped, only re-ordered, and is re-probed
     * once the window elapses). This applies regardless of {@link #getLoadBalance()} mode and bounds the cost
     * of an IP that silently black-holes packets.
     *
     * @return {@code true} if the failed-IP cooldown is enabled
     */
    default boolean isFailedIpCooldownEnabled() {
        return true;
    }

    /**
     * @return how long a failed IP is deprioritized before it is re-probed; only used when
     * {@link #isFailedIpCooldownEnabled()} is {@code true}
     */
    default Duration getFailedIpCooldownPeriod() {
        return Duration.ofSeconds(10);
    }

    /**
     * @return the disableUrlEncodingForBoundRequests
     */
    boolean isDisableUrlEncodingForBoundRequests();

    /**
     * @return true if AHC is to use a LAX cookie encoder, e.g. accept illegal chars in cookie value
     */
    boolean isUseLaxCookieEncoder();

    /**
     * In the case of a POST/Redirect/Get scenario where the server uses a 302 for the redirect, should AHC respond to the redirect with a GET or whatever the original method was.
     * Unless configured otherwise, for a 302, AHC, will use a GET for this case.
     *
     * @return {@code true} if strict 302 handling is to be used, otherwise {@code false}.
     */
    boolean isStrict302Handling();

    /**
     * The maximum age of a connection, or a value that is not positive (the default is negative) to keep connections
     * for as long as they last. Resolution is milliseconds.
     * <p>
     * An HTTP/1.1 connection older than this is closed instead of being returned to the pool, and the pool cleaner
     * closes one that passes it while idle in the pool; its age counts from the first time it was pooled. An HTTP/2
     * connection is retired once it has been open for between 90% and 100% of this value, the spread keeping
     * connections opened together from being replaced together. New requests then go to a new connection, and the
     * retired one closes once the streams open on it have finished, along with the requests already waiting for one
     * of its stream slots; a GOAWAY from the server fails those waiting requests, as it does on any connection. A
     * request that reaches a retired connection it can no longer use is sent again on a new one. Retirement never
     * interrupts an exchange in flight, so a long-lived response keeps its connection open past this age.
     * <p>
     * A retired connection no longer counts against {@code maxConnections} or {@code maxConnectionsPerHost}, so its
     * replacement can open while its streams finish. The bound on requests waiting for a stream slot is per
     * connection, a retired one included. Requests that arrive between the retirement and the registration of the
     * replacement each open a connection of their own, as they do on the first request to a host and after a GOAWAY;
     * all but one of those close after the request they were opened for.
     *
     * @return the maximum age of a pooled HTTP/1.1 or multiplexed HTTP/2 connection
     */
    Duration getConnectionTtl();

    boolean isUseOpenSsl();

    boolean isUseInsecureTrustManager();

    /**
     * @return true to disable all HTTPS behaviors AT ONCE, such as hostname verification and SNI
     */
    boolean isDisableHttpsEndpointIdentificationAlgorithm();

    /**
     * @return the array of enabled protocols
     */
    @Nullable
    String[] getEnabledProtocols();

    /**
     * @return the array of enabled cipher suites
     */
    @Nullable
    String[] getEnabledCipherSuites();

    /**
     * @return if insecure cipher suites must be filtered out (only used when not explicitly passing enabled cipher suites)
     */
    boolean isFilterInsecureCipherSuites();

    /**
     * @return true if HTTP/2 is enabled (negotiated via ALPN for HTTPS connections)
     */
    default boolean isHttp2Enabled() {
        return true;
    }

    /**
     * This is also the per-stream flow-control bound for response data queued while a
     * {@link ResponseBodyControl} is suspended. Aggregate queued data can scale with the number of concurrent suspended
     * streams; use {@link #getHttp2MaxConcurrentStreams()} to bound that concurrency.
     *
     * @return the HTTP/2 initial window size in bytes, defaults to 16777216 (16 MiB)
     */
    default int getHttp2InitialWindowSize() {
        return 16_777_216;
    }

    /**
     * @return the HTTP/2 max frame size in bytes, must be between 16384 and 16777215 per RFC 7540 §4.2
     */
    default int getHttp2MaxFrameSize() {
        return 16_384;
    }

    /**
     * @return the HTTP/2 HPACK header table size in bytes, defaults to 4096
     */
    default int getHttp2HeaderTableSize() {
        return 4_096;
    }

    /**
     * @return the HTTP/2 max header list size in bytes, defaults to 8192
     */
    default int getHttp2MaxHeaderListSize() {
        return 8_192;
    }

    /**
     * This setting can be combined with {@link #getHttp2InitialWindowSize()} to bound response data queued for
     * concurrently suspended HTTP/2 streams.
     *
     * @return the HTTP/2 max concurrent streams per connection, -1 means unlimited (server-controlled)
     */
    default int getHttp2MaxConcurrentStreams() {
        return -1;
    }

    /**
     * @return the maximum number of bytes a single HTTP/2 response body may decompress to before the stream
     *         is failed. Guards against decompression-bomb responses — a tiny compressed body that inflates
     *         to gigabytes and can OOM the client (the limit is enforced transparently when automatic
     *         decompression is enabled). {@code 0} disables the limit. Defaults to 256 MiB.
     */
    default long getHttp2MaxDecompressedResponseSize() {
        return 256L * 1024 * 1024;
    }

    /**
     * @return the interval between HTTP/2 PING keepalive frames, {@link Duration#ZERO} disables pinging
     */
    default Duration getHttp2PingInterval() {
        return Duration.ZERO;
    }

    /**
     * @return true if cleartext HTTP/2 (h2c) via prior knowledge is enabled for non-TLS connections
     */
    default boolean isHttp2CleartextEnabled() {
        return false;
    }

    /**
     * @return the size of the SSL session cache, 0 means using the default value
     */
    int getSslSessionCacheSize();

    /**
     * @return the SSL session timeout in seconds, 0 means using the default value
     */
    int getSslSessionTimeout();

    int getHttpClientCodecMaxInitialLineLength();

    int getHttpClientCodecMaxHeaderSize();

    int getHttpClientCodecMaxChunkSize();

    int getHttpClientCodecInitialBufferSize();

    boolean isDisableZeroCopy();

    int getHandshakeTimeout();

    @Nullable
    SslEngineFactory getSslEngineFactory();

    int getChunkedFileChunkSize();

    int getWebSocketMaxBufferSize();

    /**
     * @return the most bytes one {@code permessage-deflate} message may inflate to before the connection is
     *         failed, or {@code 0} for no limit; each frame, if fragments are not aggregated. The frame and
     *         buffer limits only bound compressed bytes.
     */
    default int getWebSocketMaxDecompressedFrameSize() {
        return getWebSocketMaxBufferSize();
    }

    int getWebSocketMaxFrameSize();

    boolean isKeepEncodingHeader();

    Duration getShutdownQuietPeriod();

    Duration getShutdownTimeout();

    Map<ChannelOption<Object>, Object> getChannelOptions();

    @Nullable
    EventLoopGroup getEventLoopGroup();

    /**
     * Return the {@link AddressResolverGroup} used for asynchronous DNS resolution.
     * <p>
     * When non-null, this resolver group is used for hostname resolution instead of
     * the per-request {@link io.netty.resolver.NameResolver}. For example,
     * Netty's {@link io.netty.resolver.dns.DnsAddressResolverGroup} provides
     * non-blocking DNS lookups with inflight coalescing across concurrent requests for
     * the same hostname.
     * <p>
     * By default this returns {@code null}, preserving the legacy per-request name
     * resolver behavior. Set via
     * {@link DefaultAsyncHttpClientConfig.Builder#setAddressResolverGroup(AddressResolverGroup)}.
     *
     * @return the {@link AddressResolverGroup} or {@code null} to use per-request resolvers
     */
    @Nullable
    default AddressResolverGroup<InetSocketAddress> getAddressResolverGroup() {
        return null;
    }

    /**
     * Whether SOCKS5 proxies resolve destination hostnames. Disabled by default.
     * <p>
     * When enabled, custom name resolvers and address resolver groups are skipped for the destination
     * host, and {@link AsyncHandler#onTcpConnectAttempt(InetSocketAddress)} receives an unresolved address.
     * IP literals and explicit request addresses are unaffected.
     *
     * @return whether SOCKS5 remote DNS is enabled
     * @see DefaultAsyncHttpClientConfig.Builder#setSocks5RemoteDnsEnabled(boolean)
     */
    default boolean isSocks5RemoteDnsEnabled() {
        return false;
    }

    /**
     * Whether a native transport was explicitly requested. Note that {@code false} no longer forces NIO:
     * a native transport is auto-selected whenever its library is on the classpath. Set
     * {@code -Dio.netty.transport.noNative=true} to force NIO.
     *
     * @return true if a native transport was explicitly requested
     */
    boolean isUseNativeTransport();

    boolean isUseOnlyEpollNativeTransport();

    @Nullable
    Consumer<Channel> getHttpAdditionalChannelInitializer();

    @Nullable
    Consumer<Channel> getWsAdditionalChannelInitializer();

    ResponseBodyPartFactory getResponseBodyPartFactory();

    @Nullable
    ChannelPool getChannelPool();

    @Nullable
    ConnectionSemaphoreFactory getConnectionSemaphoreFactory();

    @Nullable
    Timer getNettyTimer();

    /**
     * @return the duration between tick of {@link HashedWheelTimer}
     */
    long getHashedWheelTimerTickDuration();

    /**
     * @return the size of the hashed wheel {@link HashedWheelTimer}
     */
    int getHashedWheelTimerSize();

    KeepAliveStrategy getKeepAliveStrategy();

    boolean isValidateResponseHeaders();

    boolean isAggregateWebSocketFrameFragments();

    boolean isEnableWebSocketCompression();

    boolean isTcpNoDelay();

    boolean isSoReuseAddress();

    boolean isSoKeepAlive();

    int getSoLinger();

    int getSoSndBuf();

    int getSoRcvBuf();

    @Nullable
    ByteBufAllocator getAllocator();

    int getIoThreadsCount();

    /**
     * Indicates whether the Authorization header should be stripped during redirects to a different domain.
     *
     * @return true if the Authorization header should be stripped, false otherwise.
     */
    default boolean isStripAuthorizationOnRedirect() {
        // By default, we throw, so that existing implementations don't break.
        throw new UnsupportedOperationException("IsStripAuthorizationOnRedirect is not supported by " + getClass().getName());
    }

    enum ResponseBodyPartFactory {

        EAGER {
            @Override
            public HttpResponseBodyPart newResponseBodyPart(ByteBuf buf, boolean last) {
                return new EagerResponseBodyPart(buf, last);
            }
        },

        LAZY {
            @Override
            public HttpResponseBodyPart newResponseBodyPart(ByteBuf buf, boolean last) {
                return new LazyResponseBodyPart(buf, last);
            }
        };

        public abstract HttpResponseBodyPart newResponseBodyPart(ByteBuf buf, boolean last);
    }
}
