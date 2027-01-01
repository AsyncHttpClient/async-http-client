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

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelConfig;
import io.netty.channel.ChannelFactory;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.IoEventLoopGroup;
import io.netty.channel.IoHandler;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.ChannelGroupFuture;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpDecoderConfig;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpHeadersFactory;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.websocketx.WebSocket08FrameDecoder;
import io.netty.handler.codec.http.websocketx.WebSocket08FrameEncoder;
import io.netty.handler.codec.http.websocketx.WebSocketFrameAggregator;
import io.netty.handler.codec.http.websocketx.extensions.compression.WebSocketClientCompressionHandler;
import io.netty.handler.codec.http2.DefaultHttp2Connection;
import io.netty.handler.codec.http2.DefaultHttp2ResetFrame;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2Exception;
import io.netty.handler.codec.http2.Http2FrameCodec;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.handler.codec.http2.Http2GoAwayFrame;
import io.netty.handler.codec.http2.Http2SettingsFrame;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.logging.LogLevel;
import io.netty.handler.logging.LoggingHandler;
import io.netty.handler.proxy.ProxyHandler;
import io.netty.handler.proxy.Socks4ProxyHandler;
import io.netty.handler.proxy.Socks5ProxyHandler;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.stream.ChunkedWriteHandler;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.resolver.NameResolver;
import io.netty.resolver.NoopAddressResolverGroup;
import io.netty.util.Timer;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.GlobalEventExecutor;
import io.netty.util.concurrent.ImmediateEventExecutor;
import io.netty.util.concurrent.Promise;
import io.netty.util.concurrent.ScheduledFuture;
import io.netty.util.internal.PlatformDependent;
import org.asynchttpclient.AsyncHandler;
import org.asynchttpclient.AsyncHttpClientConfig;
import org.asynchttpclient.ClientStats;
import org.asynchttpclient.HostStats;
import org.asynchttpclient.Realm;
import org.asynchttpclient.SslEngineFactory;
import org.asynchttpclient.channel.ChannelPool;
import org.asynchttpclient.channel.ChannelPoolPartitioning;
import org.asynchttpclient.channel.NoopChannelPool;
import org.asynchttpclient.netty.NettyResponseFuture;
import org.asynchttpclient.netty.OnLastHttpContentCallback;
import org.asynchttpclient.netty.handler.AsyncHttpClientHandler;
import org.asynchttpclient.netty.handler.Http1ContentDecompressor;
import org.asynchttpclient.netty.handler.Http2Handler;
import org.asynchttpclient.netty.handler.Http2PingHandler;
import org.asynchttpclient.netty.handler.HttpHandler;
import org.asynchttpclient.netty.handler.WebSocketHandler;
import org.asynchttpclient.netty.request.NettyRequest;
import org.asynchttpclient.netty.request.NettyRequestSender;
import org.asynchttpclient.netty.ssl.DefaultSslEngineFactory;
import org.asynchttpclient.proxy.ProxyServer;
import org.asynchttpclient.proxy.ProxyType;
import org.asynchttpclient.uri.Uri;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public class ChannelManager {

    public static final String HTTP_CLIENT_CODEC = "http";
    public static final String SSL_HANDLER = "ssl";
    public static final String SOCKS_HANDLER = "socks";
    public static final String INFLATER_HANDLER = "inflater";
    public static final String CHUNKED_WRITER_HANDLER = "chunked-writer";
    public static final String WS_DECODER_HANDLER = "ws-decoder";
    public static final String WS_FRAME_AGGREGATOR = "ws-aggregator";
    public static final String WS_COMPRESSOR_HANDLER = "ws-compressor";
    public static final String WS_ENCODER_HANDLER = "ws-encoder";
    public static final String AHC_HTTP_HANDLER = "ahc-http";
    public static final String AHC_WS_HANDLER = "ahc-ws";
    public static final String LOGGING_HANDLER = "logging";
    public static final String HTTP2_FRAME_CODEC = "http2-frame-codec";
    public static final String HTTP2_MULTIPLEX = "http2-multiplex";
    public static final String AHC_HTTP2_HANDLER = "ahc-http2";
    private static final String TARGET_SSL_HANDLER = "target-ssl";
    private static final Logger LOGGER = LoggerFactory.getLogger(ChannelManager.class);
    // Guards the one-time WARN emitted when a native transport was requested but is unavailable and we
    // fall back to NIO. Logged once per JVM to avoid spamming logs when many clients are created.
    private static final AtomicBoolean NATIVE_FALLBACK_WARNED = new AtomicBoolean();
    // Guards the one-time WARN emitted when io_uring allocation fails and we fall back to epoll.
    private static final AtomicBoolean IO_URING_FALLBACK_WARNED = new AtomicBoolean();
    private final AsyncHttpClientConfig config;
    private final SslEngineFactory sslEngineFactory;
    private final EventLoopGroup eventLoopGroup;
    private final boolean allowReleaseEventLoopGroup;
    private final Bootstrap httpBootstrap;
    private final Bootstrap wsBootstrap;
    // Channel options, resolved from config once at construction, applied to each channel from the channel
    // initializer instead of via Bootstrap#option to avoid Netty's synchronized per-connect options map (issue #2218).
    private final Map.Entry<ChannelOption<?>, Object>[] channelOptions;
    private final long handshakeTimeout;
    // connectionTtl in milliseconds, bounding the age of every HTTP/2 connection; not positive means unbounded,
    // the same conversion and test DefaultChannelPool applies to HTTP/1.1 connections.
    private final long http2ConnectionTtl;
    private final @Nullable AddressResolverGroup<InetSocketAddress> addressResolverGroup;

    private final ChannelPool channelPool;
    // Bounded, unlike WebSocketClientCompressionHandler.INSTANCE, since the frame and buffer limits only
    // bound compressed bytes. @Sharable, so one instance serves every channel.
    private final WebSocketClientCompressionHandler webSocketCompressionHandler;
    private final ChannelGroup openChannels;
    // HTTP/2 registry, grouped by per-host base key so a permit-starved round-robin request can find a
    // sibling-IP connection (issue #2214). Outer key: the per-host base partition key. Inner key: the full
    // partition key actually registered — the per-IP RoundRobinPartitionKey in LoadBalance.ROUND_ROBIN
    // mode, or the plain base key otherwise (then the inner map holds a single entry under that key).
    private final ConcurrentHashMap<Object, ConcurrentHashMap<Object, Channel>> http2Connections = new ConcurrentHashMap<>();
    // Requests that could not acquire a connection permit and are waiting — off the event loop, WITHOUT
    // blocking their caller thread — for a sibling HTTP/2 connection to the same origin to be registered so
    // they can multiplex onto it. Keyed by the per-host base key ({@link #baseKeyOf} of the registration
    // partition key), so a request pinned to one IP is woken by a connection registered for ANY IP of the
    // host and can multiplex onto that sibling (issue #2214). Each waiter is invoked with the registered
    // channel when one appears, or with {@code null} when the client is closing so it can fail its request
    // rather than hang (its request-timeout is not scheduled yet at this point). See NettyRequestSender's
    // HTTP/2 deferral.
    private final ConcurrentHashMap<Object, Set<Consumer<Channel>>> http2ConnectionWaiters = new ConcurrentHashMap<>();
    // Hosts a connection has already finished a handshake with as HTTP/1.1. Sticky, because the waiter is
    // armed after the handshake that decided it, so an edge alone would fire into an empty waiter set.
    // ALPN is per-connection, so this can be wrong for a mixed fleet; registerHttp2Connection clears it.
    // Being wrong costs a parked request the sibling connection it might have multiplexed onto (#2214).
    // Bounded because nothing prunes it.
    private static final int MAX_KNOWN_NON_HTTP2 = 1024;
    private final Set<Object> knownNonHttp2 = ConcurrentHashMap.newKeySet();
    // Set once, permanently, when the client closes and sweeps its waiters (failHttp2ConnectionWaiters). Read
    // by addHttp2ConnectionWaiter to fail-closed against a request that arms a waiter in the window between the
    // sweep and nettyTimer.stop() — such a waiter would otherwise be neither woken nor timed out, hanging its
    // request forever. See addHttp2ConnectionWaiter and NettyRequestSender's Http2ConnectionWaiter.arm().
    private volatile boolean waitersClosed;

    private AsyncHttpClientHandler wsHandler;
    private Http2Handler http2Handler;

    // Handler classes are looked up by name, and not initialized, because the native transports are optional deps.
    private boolean isIoType(IoEventLoopGroup eventLoopGroup, String ioHandlerClassName) {
        final Class<?> clazz;
        try {
            clazz = Class.forName(ioHandlerClassName, false, getClass().getClassLoader());
        } catch (ClassNotFoundException ignored) {
            return false;
        }
        return IoHandler.class.isAssignableFrom(clazz) && eventLoopGroup.isIoType(clazz.asSubclass(IoHandler.class));
    }

    public ChannelManager(final AsyncHttpClientConfig config, Timer nettyTimer) {
        this.config = config;
        webSocketCompressionHandler = new WebSocketClientCompressionHandler(config.getWebSocketMaxDecompressedFrameSize());

        sslEngineFactory = config.getSslEngineFactory() != null ? config.getSslEngineFactory() : new DefaultSslEngineFactory();
        try {
            sslEngineFactory.init(config);
        } catch (SSLException e) {
            throw new RuntimeException("Could not initialize SslEngineFactory", e);
        }

        ChannelPool channelPool = config.getChannelPool();
        if (channelPool == null) {
            if (config.isKeepAlive()) {
                channelPool = new DefaultChannelPool(config, nettyTimer);
            } else {
                channelPool = NoopChannelPool.INSTANCE;
            }
        }

        this.channelPool = channelPool;
        openChannels = new DefaultChannelGroup("asyncHttpClient", GlobalEventExecutor.INSTANCE);
        handshakeTimeout = config.getHandshakeTimeout();
        // Null was never rejected, and only DefaultChannelPool dereferences it, so a client with its own pool or
        // without keep-alive could be built with it.
        Duration connectionTtl = config.getConnectionTtl();
        long connectionTtlMillis;
        try {
            connectionTtlMillis = connectionTtl != null ? connectionTtl.toMillis() : -1;
        } catch (ArithmeticException tooLongForMillis) {
            // A Duration beyond Long.MAX_VALUE milliseconds (ChronoUnit.FOREVER's, say) is as good as unbounded.
            connectionTtlMillis = -1;
        }
        http2ConnectionTtl = connectionTtlMillis;

        // check if external EventLoopGroup is defined
        ThreadFactory threadFactory = config.getThreadFactory() != null ? config.getThreadFactory() : new DefaultThreadFactory(config.getThreadPoolName());
        EventLoopGroup configuredEventLoopGroup = config.getEventLoopGroup();
        allowReleaseEventLoopGroup = configuredEventLoopGroup == null;
        TransportFactory<? extends Channel, ? extends EventLoopGroup> transportFactory;
        EventLoopGroup localEventLoopGroup;

        if (configuredEventLoopGroup == null) {
            if (config.isUseNativeTransport()) {
                transportFactory = getNativeTransportFactory(config);
            } else {
                transportFactory = autoSelectTransportFactory();
            }
            try {
                localEventLoopGroup = transportFactory.newEventLoopGroup(config.getIoThreadsCount(), threadFactory);
            } catch (Throwable t) {
                if (transportFactory instanceof IoUringTransportFactory && EpollTransportFactory.isAvailable()) {
                    if (IO_URING_FALLBACK_WARNED.compareAndSet(false, true)) {
                        LOGGER.warn("io_uring event loop group creation failed ({}); falling back to epoll. "
                                + "io_uring rings count against RLIMIT_MEMLOCK (~76 KB per io thread, "
                                + "{} threads requested); raise 'ulimit -l' to use io_uring.",
                                t, config.getIoThreadsCount());
                    }
                    transportFactory = new EpollTransportFactory();
                    localEventLoopGroup = transportFactory.newEventLoopGroup(config.getIoThreadsCount(), threadFactory);
                } else {
                    throw t;
                }
            }
        } else {
            localEventLoopGroup = configuredEventLoopGroup;
            transportFactory = transportFactoryOf(configuredEventLoopGroup);
        }

        this.eventLoopGroup = localEventLoopGroup;
        channelOptions = buildChannelOptions(config);
        httpBootstrap = newBootstrap(transportFactory, eventLoopGroup);
        wsBootstrap = newBootstrap(transportFactory, eventLoopGroup);

        // Use the address resolver group from config if provided; otherwise null (legacy per-request resolution)
        addressResolverGroup = config.getAddressResolverGroup();
    }

    // Since Netty 4.2 a group is a MultiThreadIoEventLoopGroup parameterized with an IoHandler, so its class no
    // longer tells the transport apart: the per-transport group types are deprecated and io_uring never had one
    // (issue #2121). Ask the group which handler it runs, as our channels must be registrable on it.
    private TransportFactory<? extends Channel, ? extends EventLoopGroup> transportFactoryOf(EventLoopGroup eventLoopGroup) {
        if (eventLoopGroup instanceof IoEventLoopGroup) {
            IoEventLoopGroup ioEventLoopGroup = (IoEventLoopGroup) eventLoopGroup;
            if (isIoType(ioEventLoopGroup, "io.netty.channel.nio.NioIoHandler")) {
                return NioTransportFactory.INSTANCE;
            }
            if (isIoType(ioEventLoopGroup, "io.netty.channel.epoll.EpollIoHandler")) {
                return new EpollTransportFactory();
            }
            if (isIoType(ioEventLoopGroup, "io.netty.channel.kqueue.KQueueIoHandler")) {
                return new KQueueTransportFactory();
            }
            if (isIoType(ioEventLoopGroup, "io.netty.channel.uring.IoUringIoHandler")) {
                return new IoUringTransportFactory();
            }
        }
        throw new IllegalArgumentException("Unsupported event loop group " + eventLoopGroup.getClass().getName()
                + ": it runs no known IoHandler (NIO, epoll, kqueue or io_uring)");
    }

    private static TransportFactory<? extends Channel, ? extends EventLoopGroup> getNativeTransportFactory(AsyncHttpClientConfig config) {
        // If we are running on macOS then use KQueue
        if (PlatformDependent.isOsx()) {
            if (KQueueTransportFactory.isAvailable()) {
                return new KQueueTransportFactory();
            }
        }

        // If we're not running on Windows then we're probably running on Linux.
        // We will check if Io_Uring is available or not. If available, return IoUringTransportFactory.
        // Else
        // We will check if Epoll is available or not. If available, return EpollTransportFactory.
        // If none of these match then no native transport is available; instead of failing client
        // construction we degrade gracefully to NIO (which is always available) and warn once.
        if (!PlatformDependent.isWindows()) {
            if (IoUringTransportFactory.isAvailable() && !config.isUseOnlyEpollNativeTransport()) {
                return new IoUringTransportFactory();
            } else if (EpollTransportFactory.isAvailable()) {
                return new EpollTransportFactory();
            }
        }

        // No suitable native transport (Epoll, Io_Uring or KQueue) on this platform. Native transport was
        // requested but cannot be honored (e.g. Windows, a minimal image without the native libs, or the
        // native library failed to load), so fall back to the portable NIO transport rather than throwing.
        if (NATIVE_FALLBACK_WARNED.compareAndSet(false, true)) {
            LOGGER.warn("Native transport requested (useNativeTransport=true) but no native transport "
                    + "(Epoll, Io_Uring or KQueue) is available on this platform; falling back to NIO.");
        }
        return NioTransportFactory.INSTANCE;
    }

    // Default when useNativeTransport is unset: native transport if its lib is on the classpath (silently),
    // else NIO. Use -Dio.netty.transport.noNative=true to force NIO.
    private static TransportFactory<? extends Channel, ? extends EventLoopGroup> autoSelectTransportFactory() {
        if (PlatformDependent.isOsx()) {
            if (KQueueTransportFactory.isAvailable()) {
                return new KQueueTransportFactory();
            }
        } else if (!PlatformDependent.isWindows()) {
            // Prefer epoll: io_uring needs RLIMIT_MEMLOCK (often constrained in CI/containers).
            if (EpollTransportFactory.isAvailable()) {
                return new EpollTransportFactory();
            } else if (IoUringTransportFactory.isAvailable()) {
                return new IoUringTransportFactory();
            }
        }
        return NioTransportFactory.INSTANCE;
    }

    public static boolean isSslHandlerConfigured(ChannelPipeline pipeline) {
        return pipeline.get(SSL_HANDLER) != null;
    }

    private static Bootstrap newBootstrap(ChannelFactory<? extends Channel> channelFactory, EventLoopGroup eventLoopGroup) {
        // Channel options are intentionally NOT set on the Bootstrap. Netty's AbstractBootstrap applies them
        // per-connect by copying the shared options map under "synchronized (options)" in newOptionsArray(),
        // which serializes every outbound connection on a single monitor (issue #2218). Instead, we apply the
        // pre-resolved options to each Channel from the channel initializer via Channel.config(), keeping the
        // Bootstrap options map empty and removing that global lock from the connect path.
        return new Bootstrap().channelFactory(channelFactory).group(eventLoopGroup);
    }

    /**
     * Resolves the configured {@link ChannelOption}s from the client config exactly once. Values and conditional
     * options (connect timeout, SO_LINGER, buffer sizes) are computed here so the per-connection path only iterates
     * a fixed array and never re-reads the config.
     */
    @SuppressWarnings("unchecked")
    private static Map.Entry<ChannelOption<?>, Object>[] buildChannelOptions(AsyncHttpClientConfig config) {
        Map<ChannelOption<?>, Object> options = new LinkedHashMap<>();
        options.put(ChannelOption.ALLOCATOR, config.getAllocator() != null ? config.getAllocator() : ByteBufAllocator.DEFAULT);
        options.put(ChannelOption.TCP_NODELAY, config.isTcpNoDelay());
        options.put(ChannelOption.SO_REUSEADDR, config.isSoReuseAddress());
        options.put(ChannelOption.SO_KEEPALIVE, config.isSoKeepAlive());
        options.put(ChannelOption.AUTO_CLOSE, false);

        long connectTimeout = config.getConnectTimeout().toMillis();
        if (connectTimeout > 0) {
            connectTimeout = Math.min(connectTimeout, Integer.MAX_VALUE);
            options.put(ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) connectTimeout);
        }

        if (config.getSoLinger() >= 0) {
            options.put(ChannelOption.SO_LINGER, config.getSoLinger());
        }

        if (config.getSoSndBuf() >= 0) {
            options.put(ChannelOption.SO_SNDBUF, config.getSoSndBuf());
        }

        if (config.getSoRcvBuf() >= 0) {
            options.put(ChannelOption.SO_RCVBUF, config.getSoRcvBuf());
        }

        // User-supplied options last so they can override the defaults above, matching the previous Bootstrap order.
        options.putAll(config.getChannelOptions());

        return options.entrySet().toArray(new Map.Entry[0]);
    }

    /**
     * Applies the pre-resolved channel options to a freshly created channel. Invoked from the channel initializer
     * (once per connection, on the channel's event loop, before the channel is connected), mirroring what
     * {@link Bootstrap#option} would otherwise do but without the shared, synchronized options map.
     * <p>
     * The per-option handling mirrors Netty's {@code AbstractBootstrap#setChannelOption}: an unknown option is
     * warned about and skipped, and a failure to set an option is warned about and rethrown so the channel is
     * closed rather than connecting with a half-applied configuration.
     */
    @SuppressWarnings("unchecked")
    private void applyChannelOptions(Channel channel) {
        ChannelConfig channelConfig = channel.config();
        for (Map.Entry<ChannelOption<?>, Object> option : channelOptions) {
            ChannelOption<Object> key = (ChannelOption<Object>) option.getKey();
            try {
                if (!channelConfig.setOption(key, option.getValue())) {
                    LOGGER.warn("Unknown channel option '{}' for channel '{}'", key, channel);
                }
            } catch (Throwable t) {
                LOGGER.warn("Failed to set channel option '{}' with value '{}' for channel '{}'", key, option.getValue(), channel, t);
                throw t;
            }
        }
    }

    public void configureBootstraps(NettyRequestSender requestSender) {
        final AsyncHttpClientHandler httpHandler = new HttpHandler(config, this, requestSender);
        wsHandler = new WebSocketHandler(config, this, requestSender);
        http2Handler = new Http2Handler(config, this, requestSender);

        httpBootstrap.handler(new ChannelInitializer<Channel>() {
            @Override
            protected void initChannel(Channel ch) {
                applyChannelOptions(ch);

                ChannelPipeline pipeline = ch.pipeline()
                        .addLast(HTTP_CLIENT_CODEC, newHttpClientCodec());

                if (config.isEnableAutomaticDecompression()) {
                    // Add automatic decompression if desired
                    pipeline = pipeline.addLast(INFLATER_HANDLER, newHttpContentDecompressor());
                }

                pipeline = pipeline
                        .addLast(CHUNKED_WRITER_HANDLER, new ChunkedWriteHandler())
                        .addLast(AHC_HTTP_HANDLER, httpHandler);

                if (LOGGER.isTraceEnabled()) {
                    pipeline.addFirst(LOGGING_HANDLER, new LoggingHandler(LogLevel.TRACE));
                }

                if (config.getHttpAdditionalChannelInitializer() != null) {
                    config.getHttpAdditionalChannelInitializer().accept(ch);
                }
            }
        });

        wsBootstrap.handler(new ChannelInitializer<Channel>() {
            @Override
            protected void initChannel(Channel ch) {
                applyChannelOptions(ch);

                ChannelPipeline pipeline = ch.pipeline()
                        .addLast(HTTP_CLIENT_CODEC, newHttpClientCodec())
                        .addLast(AHC_WS_HANDLER, wsHandler);

                if (config.isEnableWebSocketCompression()) {
                    pipeline.addBefore(AHC_WS_HANDLER, WS_COMPRESSOR_HANDLER, webSocketCompressionHandler);
                }

                if (LOGGER.isTraceEnabled()) {
                    pipeline.addFirst(LOGGING_HANDLER, new LoggingHandler(LogLevel.TRACE));
                }

                if (config.getWsAdditionalChannelInitializer() != null) {
                    config.getWsAdditionalChannelInitializer().accept(ch);
                }
            }
        });
    }

    /**
     * The HTTP/1.1 decompressor, bounded so a decompression bomb — a small, highly compressible body that
     * inflates without limit — fails the exchange instead of exhausting the heap. The ceiling comes from
     * {@link AsyncHttpClientConfig#getMaxDecompressedResponseSize()} (256 MiB by default, {@code 0} to
     * disable); see {@link Http1ContentDecompressor} for why Netty's own {@code maxAllocation} argument
     * does not provide this. While the response is suspended, it also stops decompressing a body whose
     * {@code Content-Encoding} it handles.
     */
    private Http1ContentDecompressor newHttpContentDecompressor() {
        return new Http1ContentDecompressor(config.isKeepEncodingHeader(), config.getMaxDecompressedResponseSize());
    }

    /**
     * Whether the exchange being finished was a CONNECT that never became a tunnel. A CONNECT the proxy
     * accepted is consumed by {@link org.asynchttpclient.netty.handler.intercept.ConnectSuccessInterceptor},
     * which takes the channel over, so a CONNECT still on the future here means the proxy refused it and the
     * socket is a plaintext hop to the proxy. Pooling it would let the next exchange for that origin send the
     * origin request, {@code Authorization} included, down a hop the proxy is still reading in the clear.
     * <p>
     * The status check in {@code HttpHandler} closes this on the ordinary path, but a {@code ResponseFilter}
     * asking for a replay short-circuits {@code exitAfterIntercept} before that check runs, so the guard has
     * to live at the pool boundary too.
     */
    private static boolean isRefusedTunnel(NettyResponseFuture<?> future) {
        NettyRequest nettyRequest = future.getNettyRequest();
        return nettyRequest != null && nettyRequest.getHttpRequest().method() == HttpMethod.CONNECT;
    }

    public void tryToOfferChannelToPool(Channel channel, NettyResponseFuture<?> future, boolean keepAlive, Object partitionKey) {
        tryToOfferChannelToPool(channel, future.getAsyncHandler(), keepAlive, partitionKey, isRefusedTunnel(future));
    }

    private void tryToOfferChannelToPool(Channel channel, AsyncHandler<?> asyncHandler, boolean keepAlive, Object partitionKey,
                                         boolean refusedTunnel) {
        if (refusedTunnel) {
            LOGGER.debug("Not offering channel {} to the pool: the CONNECT on it was never established", channel);
            closeChannel(channel);
            return;
        }
        tryToOfferChannelToPool(channel, asyncHandler, keepAlive, partitionKey);
    }

    public final void tryToOfferChannelToPool(Channel channel, AsyncHandler<?> asyncHandler, boolean keepAlive, Object partitionKey) {
        if (channel.isActive() && keepAlive) {
            LOGGER.debug("Adding key: {} for channel {}", partitionKey, channel);
            Channels.setDiscard(channel);

            try {
                asyncHandler.onConnectionOffer(channel);
            } catch (Exception e) {
                LOGGER.error("onConnectionOffer crashed", e);
            }

            if (!channelPool.offer(channel, partitionKey)) {
                // rejected by pool
                closeChannel(channel);
            }
        } else {
            // not offered
            closeChannel(channel);
        }
    }

    /**
     * The per-host base partition key under which an HTTP/2 connection registered with {@code partitionKey}
     * is grouped. For a {@link RoundRobinPartitionKey} or an {@link ExplicitAddressPartitionKey} that is its
     * base (without the pinned IP / explicit address); for any other key the key is already the base.
     * Grouping waiters per host is what wakes a permit-starved request when a connection registers for a
     * different explicit address of the same host: it cannot multiplex onto that connection, but the
     * registration frees the per-host permit, so the waiter retries the permit instead of waiting out
     * connectTimeout (see NettyRequestSender.Http2ConnectionWaiter). The registry itself stays keyed by
     * the full partition key inside the per-host bucket, so exact-address lookup is unchanged.
     */
    private static Object baseKeyOf(Object partitionKey) {
        Object key = partitionKey;
        while (true) {
            if (key instanceof RoundRobinPartitionKey) {
                key = ((RoundRobinPartitionKey) key).getBaseKey();
            } else if (key instanceof ExplicitAddressPartitionKey) {
                key = ((ExplicitAddressPartitionKey) key).getBaseKey();
            } else {
                return key;
            }
        }
    }

    /**
     * Registers an HTTP/2 connection in the registry for the given partition key.
     * The connection stays in the registry (not the regular pool) to allow multiplexing —
     * multiple requests can share the same connection concurrently.
     */
    public void registerHttp2Connection(Object partitionKey, Channel channel) {
        knownNonHttp2.remove(baseKeyOf(partitionKey));
        Http2ConnectionState state = channel.attr(Http2ConnectionState.HTTP2_STATE_KEY).get();
        if (state != null) {
            state.setPartitionKey(partitionKey);
        }
        // Coalesce connections opened concurrently for the same partition (thundering herd): keep the
        // first live one canonical in the registry. A connection that lost the race is marked redundant,
        // so it serves only its own opening request and then closes (its stream's closeFuture listener
        // closes the parent once activeStreams hits 0) instead of lingering open and unregistered. A dead
        // registered entry is replaced.
        //
        // The whole coalescing mutation runs inside compute() on the outer base-key bucket so it is atomic
        // against removeHttp2Connection() pruning an emptied inner map — both hold the same bucket lock,
        // which closes the race where a prune could orphan a connection inserted into a detached inner map.
        http2Connections.compute(baseKeyOf(partitionKey), (k, byKey) -> {
            if (byKey == null) {
                byKey = new ConcurrentHashMap<>();
            }
            Channel existing = byKey.putIfAbsent(partitionKey, channel);
            if (existing != null && existing != channel) {
                boolean replacedDead = !existing.isActive() && byKey.replace(partitionKey, existing, channel);
                if (!replacedDead && state != null) {
                    state.markRedundant();
                }
            }
            return byKey;
        });
        // When the connection closes, remove it from the registry AND fail any requests still queued
        // for a stream slot. Without the latter, requests sitting in pendingOpeners when the parent
        // connection drops have no stream channel (so no channelInactive is ever delivered for them)
        // and would survive only until the request timeout fires — the silent-timeout bug of #2160.
        //
        // This listener MUST stay outside the compute() lambda above: a channel already closed at
        // registration time fires it synchronously on this thread, and re-entering computeIfPresent() on
        // the same outer bucket from within compute() would self-deadlock. Here compute() has returned.
        channel.closeFuture().addListener(future -> {
            removeHttp2Connection(partitionKey, channel);
            if (state != null) {
                state.failPendingOpeners(orphan -> failOrphanedH2Opener(orphan,
                        "HTTP/2 connection closed before a stream could be opened"));
            }
        });

        // Wake any requests parked waiting for an HTTP/2 connection to this origin (they failed to acquire a
        // connection permit and can multiplex onto this one without one). Wake with the currently-registered
        // canonical connection — which may be an already-registered one this call lost the race to — so a
        // "redundant" duplicate still lets the waiters resume onto the live connection.
        Channel registered = pollHttp2Connection(partitionKey);
        if (registered != null) {
            wakeHttp2ConnectionWaiters(partitionKey, registered);
        }
    }

    /**
     * Registers a one-shot waiter to be invoked when an HTTP/2 connection is registered for the same host
     * (or with {@code null} on client close). See the {@link #http2ConnectionWaiters} field and
     * NettyRequestSender's HTTP/2 deferral. Waiters are grouped by the per-host base key ({@link #baseKeyOf}),
     * NOT the full per-IP partition key: in round-robin mode a permit-starved request pinned to one IP must
     * be woken by a connection that registers for ANY IP of the host so it can multiplex onto that sibling
     * (issue #2214) — the per-IP registration key on its own would never wake it. The waiter must be
     * idempotent — it may be invoked by a registration, by the client-close sweep, or removed and invoked by
     * its own timeout concurrently.
     *
     * @return {@code true} if the waiter was registered; {@code false} if the client is already closing, in
     *         which case it is NOT registered and the caller must fail its request immediately rather than
     *         arm a timeout (no connection will register and the timer that would fire the deadline is being
     *         stopped). This closes the window where a request arms a waiter between the
     *         {@link #failHttp2ConnectionWaiters()} sweep and {@code nettyTimer.stop()} and then hangs forever.
     */
    public boolean addHttp2ConnectionWaiter(Object partitionKey, Consumer<Channel> onConnection) {
        http2ConnectionWaiters.computeIfAbsent(baseKeyOf(partitionKey), k -> ConcurrentHashMap.newKeySet()).add(onConnection);
        // Recheck after adding: failHttp2ConnectionWaiters sets waitersClosed BEFORE sweeping, so a waiter that
        // is not caught by the sweep (added into a bucket the sweep already passed, or a bucket it recreated)
        // observes the flag here and unregisters itself. Every waiter is therefore either swept or fails-closed.
        if (waitersClosed) {
            removeHttp2ConnectionWaiter(partitionKey, onConnection);
            return false;
        }
        return true;
    }

    public void removeHttp2ConnectionWaiter(Object partitionKey, Consumer<Channel> onConnection) {
        // Prune an emptied set under the bucket lock so an origin whose deferred requests only ever time out
        // (a saturated or unreachable host that never registers an H2 connection) does not retain one empty
        // Set per host for the client's lifetime. computeIfPresent serializes with a concurrent
        // addHttp2ConnectionWaiter on the same key; a racing add that recreates the set is re-covered by the
        // waiter's own re-poll in arm(), so no wakeup is lost.
        http2ConnectionWaiters.computeIfPresent(baseKeyOf(partitionKey), (k, waiters) -> {
            waiters.remove(onConnection);
            return waiters.isEmpty() ? null : waiters;
        });
    }

    /**
     * Records that a handshake for this key settled on HTTP/1.1 and fails anything parked waiting for an
     * HTTP/2 connection there. Without it an over-cap request waits out {@code connectTimeout} for a
     * connection the handshake has already ruled out.
     */
    void http2Unavailable(Object partitionKey) {
        Object baseKey = baseKeyOf(partitionKey);
        if (pollHttp2SiblingConnection(baseKey) != null) {
            // Another IP of this host did negotiate HTTP/2. Marking the host would strand the waiters on a
            // connection they can still multiplex onto, so leave the mark and the waiters alone.
            return;
        }
        if (knownNonHttp2.size() < MAX_KNOWN_NON_HTTP2) {
            // Past the cap an over-cap request waits out connectTimeout again, which is what it did before
            // this existed. Unbounded growth is the worse failure.
            knownNonHttp2.add(baseKey);
        }
        LOGGER.debug("HTTP/2 unavailable for key: {}, failing anything waiting for it", baseKey);
        wakeHttp2ConnectionWaiters(partitionKey, null);
    }

    public boolean isHttp2KnownUnavailable(Object partitionKey) {
        return knownNonHttp2.contains(baseKeyOf(partitionKey));
    }

    private void wakeHttp2ConnectionWaiters(Object partitionKey, Channel channel) {
        Set<Consumer<Channel>> waiters = http2ConnectionWaiters.remove(baseKeyOf(partitionKey));
        if (waiters != null) {
            for (Consumer<Channel> waiter : waiters) {
                notifyHttp2ConnectionWaiter(waiter, channel);
            }
        }
    }

    private void failHttp2ConnectionWaiters() {
        // Mark closed before the sweep so a waiter arming concurrently is either swept below or fails-closed in
        // addHttp2ConnectionWaiter — it can never remain armed-but-never-notified.
        waitersClosed = true;
        for (Object key : http2ConnectionWaiters.keySet()) {
            Set<Consumer<Channel>> waiters = http2ConnectionWaiters.remove(key);
            if (waiters != null) {
                for (Consumer<Channel> waiter : waiters) {
                    notifyHttp2ConnectionWaiter(waiter, null);
                }
            }
        }
    }

    // Invoking a waiter drives a full request send (writeRequest). Isolate failures: one waiter throwing must
    // not starve the remaining waiters, and — since wakeHttp2ConnectionWaiters runs inside
    // registerHttp2Connection, on the establishing connection's onSuccess path — must not propagate out and
    // abort that request's own semaphore release and writeRequest (which would silently leak a connection
    // permit and hang the establishing request).
    private static void notifyHttp2ConnectionWaiter(Consumer<Channel> waiter, Channel channel) {
        try {
            waiter.accept(channel);
        } catch (Throwable t) {
            LOGGER.warn("HTTP/2 connection waiter failed", t);
        }
    }

    /**
     * Fails a request that was queued in {@link Http2ConnectionState} waiting for a stream slot but can
     * never get one (the connection dropped or started draining). Releases its request body first —
     * {@code sendHttp2Frames} never ran for it, so nothing else will — to avoid leaking the body ByteBuf.
     * {@code NettyRequest.release()} is idempotent, so this is safe even if another path also releases.
     */
    private static void failOrphanedH2Opener(NettyResponseFuture<?> orphan, String message) {
        if (orphan.getNettyRequest() != null) {
            orphan.getNettyRequest().release();
        }
        orphan.abort(new IOException(message));
    }

    /**
     * Removes an HTTP/2 connection from the registry, but only if it's the currently registered
     * connection for that partition key (avoids removing a replacement connection). The emptied per-host
     * inner map is pruned atomically — computeIfPresent serializes with registerHttp2Connection's
     * compute() on the same outer bucket, so a concurrent insert cannot be lost to the prune.
     */
    public void removeHttp2Connection(Object partitionKey, Channel channel) {
        http2Connections.computeIfPresent(baseKeyOf(partitionKey), (k, byKey) -> {
            byKey.remove(partitionKey, channel);
            return byKey.isEmpty() ? null : byKey;
        });
    }

    /**
     * Returns an active, non-draining HTTP/2 connection for the given partition key, or {@code null}.
     * Unlike the regular pool, this does NOT remove the connection — it remains available for
     * concurrent multiplexed requests.
     */
    public Channel pollHttp2Connection(Object partitionKey) {
        ConcurrentHashMap<Object, Channel> byKey = http2Connections.get(baseKeyOf(partitionKey));
        if (byKey == null) {
            return null;
        }
        Channel channel = byKey.get(partitionKey);
        if (channel == null) {
            return null;
        }
        if (!channel.isActive()) {
            removeHttp2Connection(partitionKey, channel);
            return null;
        }
        Http2ConnectionState state = channel.attr(Http2ConnectionState.HTTP2_STATE_KEY).get();
        if (state != null && state.isDraining()) {
            return null;
        }
        return channel;
    }

    /**
     * Round-robin permit-starved fallback (issue #2214): returns an active, non-draining HTTP/2 connection
     * open to ANY IP of the host identified by {@code baseKey}, or {@code null} if none qualifies. Used only
     * by {@link org.asynchttpclient.netty.request.NettyRequestSender} when a request pinned to one IP cannot
     * acquire a per-host connection permit ({@code maxConnectionsPerHost}) and its own per-IP connection does
     * not exist — it may then multiplex onto a sibling-IP connection instead of failing. NOT used on the
     * happy path, which polls the exact per-IP key so load keeps spreading across IPs.
     *
     * <p>Iterates only the inner map for this host (bounded by the host's resolved-IP count). Per-key
     * validation and dead-entry eviction are delegated to {@link #pollHttp2Connection}; redundant
     * coalescing-losers are never stored, so they are never returned.
     */
    public Channel pollHttp2SiblingConnection(Object baseKey) {
        ConcurrentHashMap<Object, Channel> byKey = http2Connections.get(baseKey);
        if (byKey == null) {
            return null;
        }
        for (Object key : byKey.keySet()) {
            Channel channel = pollHttp2Connection(key);
            if (channel != null) {
                return channel;
            }
        }
        return null;
    }

    /**
     * Polls for an HTTP/2 connection by URI/virtualHost/proxy, using the same partition key logic
     * as the regular pool. Returns the connection without removing it from the registry.
     *
     * @deprecated no longer used internally. Compute the partition key at the call site — from the request
     * being dispatched, so it stays correct on the filter-replay path — and call
     * {@link #pollHttp2Connection(Object)}. Kept for binary compatibility; slated for removal in the next
     * major release.
     */
    @Deprecated
    public Channel pollHttp2(Uri uri, String virtualHost, ProxyServer proxy, ChannelPoolPartitioning connectionPoolPartitioning) {
        Object partitionKey = connectionPoolPartitioning.getPartitionKey(uri, virtualHost, proxy);
        return pollHttp2Connection(partitionKey);
    }

    /**
     * @deprecated no longer used internally. Compute the partition key at the call site — from the request
     * being dispatched, so it stays correct on the filter-replay path — and call {@link #poll(Object)}.
     * Kept for binary compatibility; slated for removal in the next major release.
     */
    @Deprecated
    public Channel poll(Uri uri, String virtualHost, ProxyServer proxy, ChannelPoolPartitioning connectionPoolPartitioning) {
        Object partitionKey = connectionPoolPartitioning.getPartitionKey(uri, virtualHost, proxy);
        return channelPool.poll(partitionKey);
    }

    public Channel poll(Object partitionKey) {
        return channelPool.poll(partitionKey);
    }

    public void removeAll(Channel connection) {
        channelPool.removeAll(connection);
    }

    private void doClose() {
        http2Connections.clear();
        ChannelGroupFuture groupFuture = openChannels.close();
        channelPool.destroy();
        groupFuture.addListener(future -> sslEngineFactory.destroy());
    }

    public void close() {
        // Fail any requests parked waiting for a sibling HTTP/2 connection to register (see the
        // http2ConnectionWaiters field): the client is closing, so no connection will arrive and their
        // request-timeout backstop is not scheduled yet. Do this synchronously up front — doClose() only
        // runs after the (possibly long) graceful EventLoopGroup shutdown, and the nettyTimer that would
        // otherwise fire their deadline is being stopped in parallel.
        failHttp2ConnectionWaiters();
        knownNonHttp2.clear();
        // Close the resolver group first while the EventLoopGroup is still active,
        // since Netty DNS resolvers may need a live EventLoop for clean shutdown.
        if (addressResolverGroup != null) {
            addressResolverGroup.close();
        }
        if (allowReleaseEventLoopGroup) {
            final long shutdownQuietPeriod = config.getShutdownQuietPeriod().toMillis();
            final long shutdownTimeout = config.getShutdownTimeout().toMillis();
            eventLoopGroup
                    .shutdownGracefully(shutdownQuietPeriod, shutdownTimeout, TimeUnit.MILLISECONDS)
                    .addListener(future -> doClose());
        } else {
            doClose();
        }
    }

    public void closeChannel(Channel channel) {
        LOGGER.debug("Closing Channel {} ", channel);
        Channels.setDiscard(channel);
        removeAll(channel);
        Channels.silentlyCloseChannel(channel);
    }

    public void registerOpenChannel(Channel channel) {
        openChannels.add(channel);
    }

    private HttpClientCodec newHttpClientCodec() {
        HttpDecoderConfig decoderConfig = new HttpDecoderConfig()
                .setMaxInitialLineLength(config.getHttpClientCodecMaxInitialLineLength())
                .setMaxHeaderSize(config.getHttpClientCodecMaxHeaderSize())
                .setMaxChunkSize(config.getHttpClientCodecMaxChunkSize())
                .setValidateHeaders(config.isValidateResponseHeaders())
                .setInitialBufferSize(config.getHttpClientCodecInitialBufferSize());
        decoderConfig.setTrailersFactory(new SmallTrailersFactory(decoderConfig.getTrailersFactory()));
        return new HttpClientCodec(decoderConfig, HttpClientCodec.DEFAULT_PARSE_HTTP_AFTER_CONNECT_REQUEST, false);
    }

    /**
     * The decoder gives every fixed-length response a trailers table from this factory, though responses almost never
     * carry trailers. The smallest table of the same factory keeps its validation and stays mutable.
     */
    private static final class SmallTrailersFactory implements HttpHeadersFactory {

        private final HttpHeadersFactory delegate;

        SmallTrailersFactory(HttpHeadersFactory delegate) {
            this.delegate = delegate;
        }

        @Override
        public HttpHeaders newHeaders() {
            return delegate.newEmptyHeaders();
        }

        @Override
        public HttpHeaders newEmptyHeaders() {
            return delegate.newEmptyHeaders();
        }
    }

    private SslHandler createSslHandler(String peerHost, int peerPort, boolean http2Allowed) {
        SSLEngine sslEngine = sslEngineFactory.newSslEngine(config, peerHost, peerPort, http2Allowed);
        SslHandler sslHandler = new SslHandler(sslEngine);
        if (handshakeTimeout > 0) {
            sslHandler.setHandshakeTimeoutMillis(handshakeTimeout);
        }
        return sslHandler;
    }

    /**
     * Inserts a tunnel's {@link SslHandler} at the head of the pipeline: ahead of every handler that has to
     * see plaintext, but behind the trace {@link LoggingHandler}, which is added first precisely so it can
     * log what goes on the wire.
     * <p>
     * The {@link #INFLATER_HANDLER} this used to be anchored on is not always there. It is added only when
     * {@code enableAutomaticDecompression} is on, and never to a WebSocket pipeline, so the insertion threw
     * {@code NoSuchElementException: inflater} and failed every HTTPS-through-an-HTTP-proxy request made with
     * decompression disabled — the configuration GHSA-7grg recommends as its workaround. Where the inflater
     * does exist it sits directly at this position, so the resulting pipeline is unchanged.
     */
    private static void addSslHandlerAtPipelineHead(ChannelPipeline pipeline, String name, SslHandler sslHandler) {
        if (pipeline.get(LOGGING_HANDLER) != null) {
            pipeline.addAfter(LOGGING_HANDLER, name, sslHandler);
        } else {
            pipeline.addFirst(name, sslHandler);
        }
    }

    public Future<Channel> updatePipelineForHttpTunneling(ChannelPipeline pipeline, Uri requestUri) {
        return updatePipelineForHttpTunneling(pipeline, requestUri, true);
    }

    /**
     * @param http2Allowed false when the realm authenticates the socket the tunnel runs over.
     */
    public Future<Channel> updatePipelineForHttpTunneling(ChannelPipeline pipeline, Uri requestUri, boolean http2Allowed) {
        Future<Channel> whenHandshaked = null;

        if (pipeline.get(HTTP_CLIENT_CODEC) != null) {
            pipeline.remove(HTTP_CLIENT_CODEC);
        }

        if (requestUri.isSecured()) {
            // For HTTPS targets, we always need to add/replace the SSL handler for the target connection
            // even if there's already an SSL handler in the pipeline (which would be for an HTTPS proxy)
            if (isSslHandlerConfigured(pipeline)) {
                // Remove existing SSL handler (for proxy) and replace with SSL handler for target
                pipeline.remove(SSL_HANDLER);
            }
            SslHandler sslHandler = createSslHandler(requestUri.getHost(), requestUri.getExplicitPort(),
                    http2Allowed && !requestUri.isWebSocket());
            whenHandshaked = sslHandler.handshakeFuture();
            addSslHandlerAtPipelineHead(pipeline, SSL_HANDLER, sslHandler);
            pipeline.addAfter(SSL_HANDLER, HTTP_CLIENT_CODEC, newHttpClientCodec());

        } else {
            // For HTTP targets, remove any existing SSL handler (from HTTPS proxy) since target is not secured
            if (isSslHandlerConfigured(pipeline)) {
                pipeline.remove(SSL_HANDLER);
            }
            pipeline.addBefore(AHC_HTTP_HANDLER, HTTP_CLIENT_CODEC, newHttpClientCodec());
        }

        if (requestUri.isWebSocket()) {
            pipeline.addAfter(AHC_HTTP_HANDLER, AHC_WS_HANDLER, wsHandler);

            if (config.isEnableWebSocketCompression()) {
                pipeline.addBefore(AHC_WS_HANDLER, WS_COMPRESSOR_HANDLER, webSocketCompressionHandler);
            }

            pipeline.remove(AHC_HTTP_HANDLER);
        }
        return whenHandshaked;
    }

    public Future<Channel> updatePipelineForHttpsTunneling(ChannelPipeline pipeline, Uri requestUri, ProxyServer proxyServer) {
        return updatePipelineForHttpsTunneling(pipeline, requestUri, true);
    }

    /**
     * @param http2Allowed false when the realm authenticates the socket the tunnel runs over.
     */
    public Future<Channel> updatePipelineForHttpsTunneling(ChannelPipeline pipeline, Uri requestUri, boolean http2Allowed) {
        Future<Channel> whenHandshaked = null;

        // Remove HTTP codec as tunnel is established
        if (pipeline.get(HTTP_CLIENT_CODEC) != null) {
            pipeline.remove(HTTP_CLIENT_CODEC);
        }

        if (requestUri.isSecured()) {
            // For HTTPS proxy to HTTPS target, we need to establish target SSL over the proxy SSL tunnel
            // The proxy SSL handler should remain as it provides the tunnel transport
            // We need to add target SSL handler that will negotiate with the target through the tunnel
            
            SslHandler sslHandler = createSslHandler(requestUri.getHost(), requestUri.getExplicitPort(),
                    http2Allowed && !requestUri.isWebSocket());
            whenHandshaked = sslHandler.handshakeFuture();

            // For HTTPS proxy tunnel, add target SSL handler after the existing proxy SSL handler
            // This creates a nested SSL setup: Target SSL -> Proxy SSL -> Network
            if (isSslHandlerConfigured(pipeline)) {
                // Insert target SSL handler after the proxy SSL handler
                pipeline.addAfter(SSL_HANDLER, TARGET_SSL_HANDLER, sslHandler);
                pipeline.addAfter(TARGET_SSL_HANDLER, HTTP_CLIENT_CODEC, newHttpClientCodec());
            } else {
                // This shouldn't happen for HTTPS proxy, but fallback: with no proxy SSL handler to nest
                // inside, this is the only one on the pipeline, so it goes at the head under its own name —
                // and the codec must then be anchored on THAT name, not on the target one never added.
                addSslHandlerAtPipelineHead(pipeline, SSL_HANDLER, sslHandler);
                pipeline.addAfter(SSL_HANDLER, HTTP_CLIENT_CODEC, newHttpClientCodec());
            }

        } else {
            // For HTTPS proxy to HTTP target, just add HTTP codec
            // The proxy SSL handler provides the tunnel and remains
            pipeline.addBefore(AHC_HTTP_HANDLER, HTTP_CLIENT_CODEC, newHttpClientCodec());
        }

        if (requestUri.isWebSocket()) {
            pipeline.addAfter(AHC_HTTP_HANDLER, AHC_WS_HANDLER, wsHandler);

            if (config.isEnableWebSocketCompression()) {
                pipeline.addBefore(AHC_WS_HANDLER, WS_COMPRESSOR_HANDLER, webSocketCompressionHandler);
            }

            pipeline.remove(AHC_HTTP_HANDLER);
        }
        
        return whenHandshaked;
    }

    public SslHandler addSslHandler(ChannelPipeline pipeline, Uri uri, String virtualHost, boolean hasSocksProxyHandler) {
        return addSslHandler(pipeline, uri, virtualHost, hasSocksProxyHandler, true);
    }

    /**
     * @param http2Allowed false for a WebSocket (no RFC 8441 support), for the hop to an HTTPS proxy, which
     *                     only ever carries HTTP/1.1, and for a realm that authenticates the socket, since
     *                     every stream of an h2 connection shares it.
     */
    public SslHandler addSslHandler(ChannelPipeline pipeline, Uri uri, String virtualHost, boolean hasSocksProxyHandler,
                                    boolean http2Allowed) {
        String peerHost;
        int peerPort;

        if (virtualHost != null) {
            int i = virtualHost.indexOf(':');
            if (i == -1) {
                peerHost = virtualHost;
                peerPort = uri.getSchemeDefaultPort();
            } else {
                peerHost = virtualHost.substring(0, i);
                peerPort = Integer.valueOf(virtualHost.substring(i + 1));
            }

        } else {
            peerHost = uri.getHost();
            peerPort = uri.getExplicitPort();
        }

        // A WebSocket connection must not negotiate h2 (no RFC 8441 support), so advertise only http/1.1 in ALPN.
        SslHandler sslHandler = createSslHandler(peerHost, peerPort, http2Allowed && !uri.isWebSocket());
        // Check if SOCKS handler actually exists in the pipeline before trying to add after it
        if (hasSocksProxyHandler && pipeline.get(SOCKS_HANDLER) != null) {
            pipeline.addAfter(SOCKS_HANDLER, SSL_HANDLER, sslHandler);
        } else {
            pipeline.addFirst(SSL_HANDLER, sslHandler);
        }
        return sslHandler;
    }

    public Future<Bootstrap> getBootstrap(Uri uri, NameResolver<InetAddress> nameResolver, ProxyServer proxy) {
        final Promise<Bootstrap> promise = ImmediateEventExecutor.INSTANCE.newPromise();

        if (uri.isWebSocket() && proxy == null) {
            return promise.setSuccess(wsBootstrap);
        }

        if (proxy != null && proxy.getProxyType().isSocks()) {
            Bootstrap socksBootstrap = httpBootstrap.clone();
            if (config.isSocks5RemoteDnsEnabled() && proxy.getProxyType() == ProxyType.SOCKS_V5) {
                socksBootstrap.resolver(NoopAddressResolverGroup.INSTANCE);
            }
            ChannelHandler httpBootstrapHandler = socksBootstrap.config().handler();

            if (addressResolverGroup != null) {
                // Use the address resolver group for async, non-blocking proxy host resolution
                InetSocketAddress unresolvedProxyAddress = InetSocketAddress.createUnresolved(proxy.getHost(), proxy.getPort());
                AddressResolver<InetSocketAddress> resolver = addressResolverGroup.getResolver(eventLoopGroup.next());
                resolver.resolve(unresolvedProxyAddress).addListener((Future<InetSocketAddress> whenProxyAddress) -> {
                    if (whenProxyAddress.isSuccess()) {
                        configureSocksBootstrap(socksBootstrap, httpBootstrapHandler, whenProxyAddress.get(), proxy, promise);
                    } else {
                        promise.setFailure(whenProxyAddress.cause());
                    }
                });
            } else {
                nameResolver.resolve(proxy.getHost()).addListener((Future<InetAddress> whenProxyAddress) -> {
                    if (whenProxyAddress.isSuccess()) {
                        InetSocketAddress proxyAddress = new InetSocketAddress(whenProxyAddress.get(), proxy.getPort());
                        configureSocksBootstrap(socksBootstrap, httpBootstrapHandler, proxyAddress, proxy, promise);
                    } else {
                        promise.setFailure(whenProxyAddress.cause());
                    }
                });
            }

        } else if (proxy != null && ProxyType.HTTPS.equals(proxy.getProxyType())) {
            // For HTTPS proxies, use HTTP bootstrap but ensure SSL connection to proxy
            // The SSL handler for connecting to the proxy will be added in the connect phase
            promise.setSuccess(httpBootstrap);
        } else {
            promise.setSuccess(httpBootstrap);
        }

        return promise;
    }

    private void configureSocksBootstrap(Bootstrap socksBootstrap, ChannelHandler httpBootstrapHandler,
                                          InetSocketAddress proxyAddress, ProxyServer proxy, Promise<Bootstrap> promise) {
        socksBootstrap.handler(new ChannelInitializer<Channel>() {
            @Override
            protected void initChannel(Channel channel) throws Exception {
                channel.pipeline().addLast(httpBootstrapHandler);

                Realm realm = proxy.getRealm();
                String username = realm != null ? realm.getPrincipal() : null;
                String password = realm != null ? realm.getPassword() : null;
                ProxyHandler socksProxyHandler;
                switch (proxy.getProxyType()) {
                    case SOCKS_V4:
                        socksProxyHandler = new Socks4ProxyHandler(proxyAddress, username);
                        break;

                    case SOCKS_V5:
                        socksProxyHandler = new Socks5ProxyHandler(proxyAddress, username, password);
                        break;

                    default:
                        throw new IllegalArgumentException("Only SOCKS4 and SOCKS5 supported at the moment.");
                }
                channel.pipeline().addFirst(SOCKS_HANDLER, socksProxyHandler);
            }
        });
        promise.setSuccess(socksBootstrap);
    }

    /**
     * Checks whether the given channel is an HTTP/2 connection: the parent that multiplexes streams, not one of
     * its stream children, which carry neither the multiplex handler nor connection state of their own.
     * <p>
     * Answered from the {@link Http2ConnectionState} attached to the connection rather than by looking
     * {@link #HTTP2_MULTIPLEX} up in the pipeline. The two are attached together, in
     * {@link #upgradePipelineToHttp2}, and agree for as long as the connection is live; a pipeline lookup,
     * though, compares handler names down the chain, and an HTTP/1.1 connection, which has no such handler, is
     * walked to the end to say no.
     * <p>
     * They part on close, where Netty's own teardown strips the pipeline and leaves the attribute: a closed
     * connection answers yes here and would have answered no to a lookup. That divergence is harmless at the
     * one internal call site, where a true answer only skips storing the per-request future on the parent,
     * and the next statement re-checks liveness and routes a closed channel to handleUnexpectedClosedChannel.
     */
    public static boolean isHttp2(Channel channel) {
        return channel.attr(Http2ConnectionState.HTTP2_STATE_KEY).get() != null;
    }

    /**
     * Checks whether the given channel is an HTTP/2 stream child channel.
     * Stream channels are single-use and don't support HTTP/1.1 operations like draining or pipeline modification.
     */
    public static boolean isHttp2StreamChannel(Channel channel) {
        return channel instanceof Http2StreamChannel;
    }

    /**
     * Returns the shared {@link Http2Handler} instance for use with stream child channels.
     */
    public Http2Handler getHttp2Handler() {
        return http2Handler;
    }

    /**
     * Upgrades the pipeline from HTTP/1.1 to HTTP/2 after ALPN negotiates "h2".
     * Removes HTTP/1.1 handlers and adds {@link Http2FrameCodec} + {@link Http2MultiplexHandler}.
     * The per-stream {@link Http2Handler} is added separately on each stream child channel.
     */
    public void upgradePipelineToHttp2(ChannelPipeline pipeline) {
        // Constructed before the pipeline is touched, so that a failure here leaves the connection intact
        // as HTTP/1.1 rather than half-upgraded. Http2Settings rejects an out-of-range value and the HPACK
        // decoder built from it rejects a non-positive max header list size; the config constructor rejects
        // both ahead of this, and the callers below fail the connection rather than letting a throw escape,
        // so this is defence in depth rather than the guard those two are.

        // Add HTTP/2 frame codec (handles connection preface, SETTINGS, PING, flow control, etc.)
        Http2Settings settings = new Http2Settings()
                .initialWindowSize(config.getHttp2InitialWindowSize())
                .maxFrameSize(config.getHttp2MaxFrameSize())
                .headerTableSize(config.getHttp2HeaderTableSize())
                .maxHeaderListSize(config.getHttp2MaxHeaderListSize())
                // RFC 9113 §8.4: AsyncHttpClient never consumes server push, so advertise ENABLE_PUSH=0.
                // A conformant server then never opens push streams; without this the client relies on
                // Netty's default and a pushing server could trip a connection-level PROTOCOL_ERROR.
                .pushEnabled(false);

        ClientHttp2FrameCodecBuilder frameCodecBuilder = new ClientHttp2FrameCodecBuilder();
        Http2FrameCodec frameCodec = frameCodecBuilder.initialSettings(settings).build();

        // Http2MultiplexHandler creates a child channel per HTTP/2 stream.
        // Server-push streams are rejected with RST_STREAM(REFUSED_STREAM).
        Http2MultiplexHandler multiplexHandler = new Http2MultiplexHandler(new ChannelInitializer<Channel>() {
            @Override
            protected void initChannel(Channel ch) {
                // Reject server push by sending RST_STREAM(REFUSED_STREAM)
                ch.writeAndFlush(new DefaultHttp2ResetFrame(Http2Error.REFUSED_STREAM))
                        .addListener(f -> ch.close());
            }
        });

        // HTTP/2 connection state for MAX_CONCURRENT_STREAMS tracking and GOAWAY draining. Its presence on
        // the channel is also what marks the connection as HTTP/2; see isHttp2.
        Http2ConnectionState state = new Http2ConnectionState();
        int configMaxStreams = config.getHttp2MaxConcurrentStreams();
        if (configMaxStreams > 0) {
            // Client's own cap; the server-advertised value (applied by the http2-settings-listener below)
            // can only lower the effective limit, never raise it above this.
            state.setClientMaxConcurrentStreams(configMaxStreams);
        }

        // Remove HTTP/1.1 specific handlers
        if (pipeline.get(HTTP_CLIENT_CODEC) != null) {
            pipeline.remove(HTTP_CLIENT_CODEC);
        }
        if (pipeline.get(INFLATER_HANDLER) != null) {
            pipeline.remove(INFLATER_HANDLER);
        }
        if (pipeline.get(CHUNKED_WRITER_HANDLER) != null) {
            pipeline.remove(CHUNKED_WRITER_HANDLER);
        }
        if (pipeline.get(AHC_HTTP_HANDLER) != null) {
            pipeline.remove(AHC_HTTP_HANDLER);
        }

        pipeline.channel().attr(SuspensionAwareHttp2LocalFlowController.CHANNEL_KEY)
                .set(frameCodecBuilder.flowController());

        // Marked before the handlers rather than after them, so there is no instant at which the pipeline
        // speaks HTTP/2 and the connection does not yet say so: a write landing there would take the
        // HTTP/1.1 branch onto an HTTP/2 pipeline. Nothing can reach this channel that early today, since
        // it is registered and pooled only once this method returns.
        pipeline.channel().attr(Http2ConnectionState.HTTP2_STATE_KEY).set(state);

        pipeline.addLast(HTTP2_FRAME_CODEC, frameCodec);
        pipeline.addLast(HTTP2_MULTIPLEX, multiplexHandler);

        // Install SETTINGS listener to update MAX_CONCURRENT_STREAMS from server
        pipeline.addLast("http2-settings-listener", new ChannelInboundHandlerAdapter() {
            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                if (msg instanceof Http2SettingsFrame) {
                    Http2SettingsFrame settingsFrame = (Http2SettingsFrame) msg;
                    Long maxStreams = settingsFrame.settings().maxConcurrentStreams();
                    if (maxStreams != null) {
                        Http2ConnectionState connState = ctx.channel().attr(Http2ConnectionState.HTTP2_STATE_KEY).get();
                        if (connState != null) {
                            connState.updateMaxConcurrentStreams(maxStreams.intValue());
                        }
                    }
                }
                ctx.fireChannelRead(msg);
            }
        });

        // Install GOAWAY handler on the parent channel to mark the connection as draining
        // and remove it from the HTTP/2 registry. GOAWAY is a connection-level frame that
        // arrives on the parent channel, not on stream child channels.
        pipeline.addLast("http2-goaway-listener", new ChannelInboundHandlerAdapter() {
            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                if (msg instanceof Http2GoAwayFrame) {
                    Http2GoAwayFrame goAwayFrame = (Http2GoAwayFrame) msg;
                    int lastStreamId = goAwayFrame.lastStreamId();
                    Http2ConnectionState connState = ctx.channel().attr(Http2ConnectionState.HTTP2_STATE_KEY).get();
                    if (connState != null) {
                        // Free the round-robin per-host permit at drain start instead of at channel close.
                        // A draining connection rejects new streams but can stay open while in-flight
                        // streams finish, and holding the permit that whole time blocks a replacement
                        // connection (issue #2214). Once-only: the closeFuture release becomes a no-op,
                        // and in DEFAULT mode no hook is installed so this does nothing. Freed before the
                        // connection stops being offered: a request refused the permit tries it once more
                        // when it finds nothing to multiplex onto, and must find it free then.
                        connState.releasePermitOnce();
                        connState.setDraining(lastStreamId);
                        Object pk = connState.getPartitionKey();
                        if (pk != null) {
                            removeHttp2Connection(pk, ctx.channel());
                        }
                        // Fail requests still queued for a stream slot: a draining connection accepts no
                        // new streams, so they can never be opened here and would otherwise wait until the
                        // connection finally closes. Fail them now so they retry on a fresh connection (the
                        // registry no longer offers this one). Already-open streams below lastStreamId are
                        // untouched and complete normally. #12
                        connState.failPendingOpeners(orphan -> failOrphanedH2Opener(orphan,
                                "HTTP/2 connection received GOAWAY; request must retry on a new connection"));
                    }
                    LOGGER.debug("HTTP/2 GOAWAY received on {}, lastStreamId={}, errorCode={}",
                            ctx.channel(), lastStreamId, goAwayFrame.errorCode());
                    // Close the connection when no more active streams
                    if (connState != null && connState.getActiveStreams() <= 0) {
                        closeChannel(ctx.channel());
                    }
                }
                ctx.fireChannelRead(msg);
            }
        });

        // Install PING handler for keepalive if configured
        long pingIntervalMs = config.getHttp2PingInterval().toMillis();
        if (pingIntervalMs > 0) {
            pipeline.addLast("http2-idle-state", new IdleStateHandler(0, 0, pingIntervalMs, TimeUnit.MILLISECONDS));
            pipeline.addLast("http2-ping", new Http2PingHandler());
        }

        // Bound the connection's age by connectionTtl. Nothing else would: the registry has no idle reaper, and PING,
        // when enabled, keeps an idle connection alive. Up to a tenth earlier than configured, never later, so that
        // connections opened together (one per IP in LoadBalance.ROUND_ROBIN, or a fleet started at once) are not all
        // replaced at the same instant every time.
        if (http2ConnectionTtl > 0) {
            long delayMillis = http2ConnectionTtl - ThreadLocalRandom.current().nextLong(http2ConnectionTtl / 10 + 1);
            pipeline.addLast("http2-connection-ttl", new Http2ConnectionTtlHandler(delayMillis));
        }
    }

    /**
     * Retires an HTTP/2 connection that reached {@code connectionTtl}. It is no longer handed out, the streams open
     * on it and the openers queued for it still run on it, and it closes once it has neither. Runs on the
     * connection's event loop.
     */
    private void retireHttp2Connection(Channel channel) {
        Http2ConnectionState state = channel.attr(Http2ConnectionState.HTTP2_STATE_KEY).get();
        if (state == null) {
            return;
        }
        // As at GOAWAY: free the round-robin permit now, so a replacement can open while streams finish here. Before
        // the registry removal: a request refused the permit tries it once more when it finds nothing to multiplex
        // onto, and a poll that misses this connection must mean the permit is free again.
        state.releasePermitOnce();
        // Must leave the registry, not just be flagged. While it is registered and active it stays the canonical
        // connection for its key, and registerHttp2Connection marks any newcomer for that key redundant: the
        // replacement would serve one request and close, and so would every connection after it until this one closed.
        // Removed before it is marked retired, so that a request which sees it retired and is sent again cannot find
        // it in the registry.
        Object partitionKey = state.getPartitionKey();
        if (partitionKey != null) {
            removeHttp2Connection(partitionKey, channel);
        }
        if (!state.retire()) {
            return;
        }
        LOGGER.debug("HTTP/2 connection {} reached connectionTtl, retiring it", channel);
        // No GOAWAY now. RFC 9113 section 6.8 asks for one before closing, and Netty's close() sends GOAWAY(NO_ERROR)
        // when this connection is closed idle. An early one would cost requests and buy nothing: a request that looked
        // this connection up just before it was retired still opens a stream on it, and a server may treat a client
        // GOAWAY as the start of its own shutdown and drop streams opened after it, as Go's HTTP/2 server does.
        // Until then a replacement may be open alongside. Section 9.1 asks clients not to open more than one
        // connection per origin and lists replacements only for stream-identifier exhaustion, TLS rekeying and
        // errors, so this overlap is a deliberate deviation of the kind LoadBalance.ROUND_ROBIN already documents,
        // bounded by the streams still in flight here.
        if (state.closeIfRetiredAndIdle()) {
            closeChannel(channel);
        }
    }

    /**
     * Upgrades and registers a proxy tunnel when the target TLS handshake negotiated HTTP/2.
     * The caller controls when this runs so the upgrade can happen immediately before the
     * tunneled request is sent.
     */
    public void upgradePipelineToHttp2AfterProxyConnect(ChannelPipeline pipeline, Object partitionKey) {
        upgradePipelineToHttp2AfterProxyConnect(pipeline, partitionKey, true);
    }

    /**
     * @param shareable false when the tunnel is authenticated, so no other principal can draw it.
     */
    public void upgradePipelineToHttp2AfterProxyConnect(ChannelPipeline pipeline, Object partitionKey, boolean shareable) {
        SslHandler targetSslHandler = (SslHandler) pipeline.get(TARGET_SSL_HANDLER);
        if (targetSslHandler == null) {
            targetSslHandler = (SslHandler) pipeline.get(SSL_HANDLER);
        }
        if (targetSslHandler != null
                && ApplicationProtocolNames.HTTP_2.equals(targetSslHandler.applicationProtocol())) {
            upgradePipelineToHttp2(pipeline);
            if (shareable) {
                registerHttp2Connection(partitionKey, pipeline.channel());
            } else {
                // Unregistered, and an h2 parent is never offered to the HTTP/1.1 pool either, so it would
                // linger holding its permit.
                Http2ConnectionState state = pipeline.channel().attr(Http2ConnectionState.HTTP2_STATE_KEY).get();
                if (state != null) {
                    state.markRedundant();
                }
                // The peer does speak h2, so don't mark the host as non-HTTP/2; just release whatever was
                // waiting for the connection this would have registered.
                wakeHttp2ConnectionWaiters(partitionKey, null);
            }
        } else if (targetSslHandler != null) {
            http2Unavailable(partitionKey);
        }
    }

    public void upgradePipelineForWebSockets(ChannelPipeline pipeline) {
        pipeline.addAfter(HTTP_CLIENT_CODEC, WS_ENCODER_HANDLER, new WebSocket08FrameEncoder(true));
        pipeline.addAfter(WS_ENCODER_HANDLER, WS_DECODER_HANDLER, new WebSocket08FrameDecoder(false,
                config.isEnableWebSocketCompression(), config.getWebSocketMaxFrameSize()));

        if (config.isAggregateWebSocketFrameFragments()) {
            pipeline.addAfter(WS_DECODER_HANDLER, WS_FRAME_AGGREGATOR, new WebSocketFrameAggregator(config.getWebSocketMaxBufferSize()));
        }

        pipeline.remove(HTTP_CLIENT_CODEC);
    }

    private OnLastHttpContentCallback newDrainCallback(final NettyResponseFuture<?> future, final Channel channel, final boolean keepAlive, final Object partitionKey) {

        // Sampled here rather than in call(), for the same reason keepAlive and partitionKey are: callers
        // hand the drain over and immediately move the future on to the NEXT request, so by the time the
        // last chunk arrives the future no longer describes the response being drained off this channel.
        final boolean refusedTunnel = isRefusedTunnel(future);

        return new OnLastHttpContentCallback(future) {
            @Override
            public void call() {
                tryToOfferChannelToPool(channel, future.getAsyncHandler(), keepAlive, partitionKey, refusedTunnel);
            }
        };
    }

    public void drainChannelAndOffer(Channel channel, NettyResponseFuture<?> future) {
        drainChannelAndOffer(channel, future, future.isKeepAlive(), PrincipalScopedPartitionKey.scope(future));
    }

    public void drainChannelAndOffer(Channel channel, NettyResponseFuture<?> future, boolean keepAlive, Object partitionKey) {
        Channels.setAttribute(channel, newDrainCallback(future, channel, keepAlive, partitionKey));
    }

    public ChannelPool getChannelPool() {
        return channelPool;
    }

    public EventLoopGroup getEventLoopGroup() {
        return eventLoopGroup;
    }

    /**
     * Return the {@link AddressResolverGroup} used for async DNS resolution, or {@code null}
     * if per-request name resolvers should be used (legacy behavior).
     */
    public @Nullable AddressResolverGroup<InetSocketAddress> getAddressResolverGroup() {
        return addressResolverGroup;
    }

    /**
     * Builds a point-in-time stats snapshot, scanning open channels and idle pooled channels once each.
     */
    public ClientStats getClientStats() {
        Map<String, ConnectionCounts> connectionsPerHost = new HashMap<>();
        for (Channel channel : openChannels) {
            SocketAddress remoteAddress = channel.remoteAddress();
            if (remoteAddress instanceof InetSocketAddress) {
                String host = ((InetSocketAddress) remoteAddress).getHostString();
                ConnectionCounts counts = connectionsPerHost.get(host);
                if (counts == null) {
                    counts = new ConnectionCounts();
                    connectionsPerHost.put(host, counts);
                }
                counts.totalConnectionCount++;
            }
        }

        for (Entry<String, Long> entry : channelPool.getIdleChannelCountPerHost().entrySet()) {
            ConnectionCounts counts = connectionsPerHost.get(entry.getKey());
            if (counts != null) {
                counts.idleConnectionCount = entry.getValue();
            }
        }

        Map<String, HostStats> statsPerHost = new HashMap<>(connectionsPerHost.size());
        for (Entry<String, ConnectionCounts> entry : connectionsPerHost.entrySet()) {
            ConnectionCounts counts = entry.getValue();
            statsPerHost.put(entry.getKey(), new HostStats(
                    counts.totalConnectionCount - counts.idleConnectionCount,
                    counts.idleConnectionCount));
        }
        return new ClientStats(statsPerHost);
    }

    private static final class ConnectionCounts {

        private long totalConnectionCount;
        private long idleConnectionCount;
    }

    /**
     * Retires its HTTP/2 connection once it has been open for the given delay. The task runs on the connection's own
     * event loop, so it is serialized with the GOAWAY and stream-close handling there, and it is cancelled when the
     * pipeline is torn down on close, so it never outlives the connection. A connection that closed before the handler
     * was added gets no task: its pipeline may be torn down already, and nothing would cancel it then.
     */
    private final class Http2ConnectionTtlHandler extends ChannelInboundHandlerAdapter {

        private final long delayMillis;
        private @Nullable ScheduledFuture<?> expiry;

        private Http2ConnectionTtlHandler(long delayMillis) {
            this.delayMillis = delayMillis;
        }

        @Override
        public void handlerAdded(ChannelHandlerContext ctx) {
            if (!ctx.channel().isActive()) {
                return;
            }
            expiry = ctx.executor().schedule(() -> retireHttp2Connection(ctx.channel()),
                    delayMillis, TimeUnit.MILLISECONDS);
        }

        @Override
        public void handlerRemoved(ChannelHandlerContext ctx) {
            ScheduledFuture<?> scheduled = expiry;
            if (scheduled != null) {
                scheduled.cancel(false);
                expiry = null;
            }
        }
    }

    private static final class ClientHttp2FrameCodecBuilder extends Http2FrameCodecBuilder {

        private final SuspensionAwareHttp2LocalFlowController flowController;

        private ClientHttp2FrameCodecBuilder() {
            // Http2FrameCodecBuilder.forClient() sets this through its package-private constructor. This subclass must
            // use the protected no-argument constructor, so set it explicitly to preserve the client factory behavior.
            gracefulShutdownTimeoutMillis(0);

            DefaultHttp2Connection connection = new DefaultHttp2Connection(false);
            flowController = new SuspensionAwareHttp2LocalFlowController(connection);
            connection.local().flowController(flowController);
            connection(connection);
        }

        private SuspensionAwareHttp2LocalFlowController flowController() {
            return flowController;
        }

        @Override
        public boolean isServer() {
            return false;
        }
    }

    /**
     * Enables connection-window refill for the lifetime of a suspended HTTP/2 response.
     */
    public void suspendHttp2ResponseBody(Channel streamChannel) {
        SuspensionAwareHttp2LocalFlowController controller = http2FlowController(streamChannel);
        try {
            controller.suspendResponse();
        } catch (Http2Exception e) {
            PlatformDependent.throwException(e);
        }
    }

    /**
     * Restores normal connection-window accounting after an HTTP/2 response stops being suspended.
     */
    public void resumeHttp2ResponseBody(Channel streamChannel) {
        http2FlowController(streamChannel).resumeResponse();
    }

    private static SuspensionAwareHttp2LocalFlowController http2FlowController(Channel streamChannel) {
        Channel parentChannel = streamChannel instanceof Http2StreamChannel
                ? ((Http2StreamChannel) streamChannel).parent()
                : streamChannel;
        SuspensionAwareHttp2LocalFlowController controller =
                parentChannel.attr(SuspensionAwareHttp2LocalFlowController.CHANNEL_KEY).get();
        if (controller == null) {
            throw new IllegalStateException("HTTP/2 response body flow controller is not installed");
        }
        return controller;
    }

    public boolean isOpen() {
        return channelPool.isOpen();
    }

    boolean isHttp2Enabled() {
        return config.isHttp2Enabled();
    }

    public boolean isHttp2CleartextEnabled() {
        return config.isHttp2Enabled() && config.isHttp2CleartextEnabled();
    }
}
