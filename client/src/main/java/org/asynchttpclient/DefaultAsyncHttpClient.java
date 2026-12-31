/*
 * Copyright 2010 Ning, Inc.
 *
 * This program is licensed to you under the Apache License, version 2.0
 * (the "License"); you may not use this file except in compliance with the
 * License.  You may obtain a copy of the License at:
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.  See the
 * License for the specific language governing permissions and limitations
 * under the License.
 *
 */
package org.asynchttpclient;

import io.netty.channel.EventLoopGroup;
import io.netty.util.HashedWheelTimer;
import io.netty.util.Timer;
import io.netty.util.concurrent.DefaultThreadFactory;
import org.asynchttpclient.channel.ChannelPool;
import org.asynchttpclient.cookie.CookieEvictionTask;
import org.asynchttpclient.cookie.CookieStore;
import org.asynchttpclient.filter.FilterContext;
import org.asynchttpclient.filter.RequestFilter;
import org.asynchttpclient.handler.resumable.RequestRangeAdjuster;
import org.asynchttpclient.netty.channel.ChannelManager;
import org.asynchttpclient.netty.request.NettyRequestSender;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

import static io.netty.handler.codec.http.HttpHeaderNames.RANGE;
import static java.util.Objects.requireNonNull;
import static org.asynchttpclient.util.HttpConstants.Methods.CONNECT;
import static org.asynchttpclient.util.HttpConstants.Methods.DELETE;
import static org.asynchttpclient.util.HttpConstants.Methods.GET;
import static org.asynchttpclient.util.HttpConstants.Methods.HEAD;
import static org.asynchttpclient.util.HttpConstants.Methods.OPTIONS;
import static org.asynchttpclient.util.HttpConstants.Methods.PATCH;
import static org.asynchttpclient.util.HttpConstants.Methods.POST;
import static org.asynchttpclient.util.HttpConstants.Methods.PUT;
import static org.asynchttpclient.util.HttpConstants.Methods.TRACE;

/**
 * Default and threadsafe implementation of {@link AsyncHttpClient}.
 */
public class DefaultAsyncHttpClient implements AsyncHttpClient {

    private static final Logger LOGGER = LoggerFactory.getLogger(DefaultAsyncHttpClient.class);
    private final AsyncHttpClientConfig config;
    private final boolean noRequestFilters;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ChannelManager channelManager;
    private final NettyRequestSender requestSender;
    private final boolean allowStopNettyTimer;
    private final Timer nettyTimer;

    /**
     * Default signature calculator to use for all requests constructed by this
     * client instance.
     */
    private @Nullable SignatureCalculator signatureCalculator;

    /**
     * Create a new HTTP Asynchronous Client using the default
     * {@link DefaultAsyncHttpClientConfig} configuration. The default
     * {@link AsyncHttpClient} that will be used will be based on the classpath
     * configuration.
     * <p>
     * If none of those providers are found, then the engine will throw an
     * IllegalStateException.
     */
    public DefaultAsyncHttpClient() {
        this(new DefaultAsyncHttpClientConfig.Builder().build());
    }

    /**
     * Create a new HTTP Asynchronous Client using the specified
     * {@link DefaultAsyncHttpClientConfig} configuration. This configuration
     * will be passed to the default {@link AsyncHttpClient} that will be
     * selected based on the classpath configuration.
     *
     * @param config a {@link DefaultAsyncHttpClientConfig}
     */
    public DefaultAsyncHttpClient(AsyncHttpClientConfig config) {

        this.config = config;
        noRequestFilters = config.getRequestFilters().isEmpty();
        final Timer configTimer = config.getNettyTimer();
        if (configTimer == null) {
            allowStopNettyTimer = true;
            nettyTimer = newNettyTimer(config);
        } else {
            allowStopNettyTimer = false;
            nettyTimer = configTimer;
        }

        channelManager = new ChannelManager(config, nettyTimer);
        requestSender = new NettyRequestSender(config, channelManager, nettyTimer, new AsyncHttpClientState(closed));
        channelManager.configureBootstraps(requestSender);

        CookieStore cookieStore = config.getCookieStore();
        if (cookieStore != null) {
            int cookieStoreCount = config.getCookieStore().incrementAndGet();
            if (
                    allowStopNettyTimer // timer is not shared
                            || cookieStoreCount == 1 // this is the first AHC instance for the shared (user-provided) timer
            ) {
                nettyTimer.newTimeout(new CookieEvictionTask(config.expiredCookieEvictionDelay(), cookieStore),
                        config.expiredCookieEvictionDelay(), TimeUnit.MILLISECONDS);
            }
        }
    }

    // Visible for testing
    ChannelManager channelManager() {
        return channelManager;
    }

    private static Timer newNettyTimer(AsyncHttpClientConfig config) {
        ThreadFactory threadFactory = config.getThreadFactory() != null ? config.getThreadFactory() : new DefaultThreadFactory(config.getThreadPoolName() + "-timer");
        HashedWheelTimer timer = new HashedWheelTimer(threadFactory, config.getHashedWheelTimerTickDuration(), TimeUnit.MILLISECONDS, config.getHashedWheelTimerSize());
        timer.start();
        return timer;
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            try {
                channelManager.close();
            } catch (Throwable t) {
                LOGGER.warn("Unexpected error on ChannelManager close", t);
            }
            CookieStore cookieStore = config.getCookieStore();
            if (cookieStore != null) {
                cookieStore.decrementAndGet();
            }
            if (allowStopNettyTimer) {
                try {
                    nettyTimer.stop();
                } catch (Throwable t) {
                    LOGGER.warn("Unexpected error on HashedWheelTimer close", t);
                }
            }
        }
    }

    @Override
    public boolean isClosed() {
        return closed.get();
    }

    @Override
    public DefaultAsyncHttpClient setSignatureCalculator(SignatureCalculator signatureCalculator) {
        this.signatureCalculator = signatureCalculator;
        return this;
    }

    @Override
    public BoundRequestBuilder prepare(String method, String url) {
        return requestBuilder(method, url);
    }

    @Override
    public BoundRequestBuilder prepareGet(String url) {
        return requestBuilder(GET, url);
    }

    @Override
    public BoundRequestBuilder prepareConnect(String url) {
        return requestBuilder(CONNECT, url);
    }

    @Override
    public BoundRequestBuilder prepareOptions(String url) {
        return requestBuilder(OPTIONS, url);
    }

    @Override
    public BoundRequestBuilder prepareHead(String url) {
        return requestBuilder(HEAD, url);
    }

    @Override
    public BoundRequestBuilder preparePost(String url) {
        return requestBuilder(POST, url);
    }

    @Override
    public BoundRequestBuilder preparePut(String url) {
        return requestBuilder(PUT, url);
    }

    @Override
    public BoundRequestBuilder prepareDelete(String url) {
        return requestBuilder(DELETE, url);
    }

    @Override
    public BoundRequestBuilder preparePatch(String url) {
        return requestBuilder(PATCH, url);
    }

    @Override
    public BoundRequestBuilder prepareTrace(String url) {
        return requestBuilder(TRACE, url);
    }

    @Override
    public BoundRequestBuilder prepareRequest(Request request) {
        return requestBuilder(request);
    }

    @Override
    public BoundRequestBuilder prepareRequest(RequestBuilder requestBuilder) {
        return prepareRequest(requestBuilder.build());
    }

    @Override
    public <T> ListenableFuture<T> executeRequest(Request request, AsyncHandler<T> handler) {
        CookieStore cookieStore = config.getCookieStore();
        try {
            // A request the client built before carries the store's cookies for the URI it had then.
            request = StoreCookies.rebind(request, null, cookieStore);
        } catch (Exception e) {
            handler.onThrowable(e);
            return new ListenableFuture.CompletedFailure<>("Failed to set cookies of request", e);
        }

        // The range offset is applied where the request filters are.
        if (noRequestFilters && request.getRangeOffset() == 0 && !(handler instanceof RequestRangeAdjuster)) {
            return execute(request, handler);
        } else {
            FilterContext<T> fc = new FilterContext.FilterContextBuilder<>(handler, request).build();
            try {
                for (RequestFilter asyncFilter : config.getRequestFilters()) {
                    fc = requireNonNull(asyncFilter.filter(fc), "filterContext");
                }
                fc = applyRangeOffset(fc);
            } catch (Exception e) {
                // The handler as the filters that ran left it: one of them may hold a resource until it terminates.
                fc.getAsyncHandler().onThrowable(e);
                return new ListenableFuture.CompletedFailure<>("preProcessRequest failed", e);
            } catch (Error e) {
                fc.getAsyncHandler().onThrowable(e);
                throw e;
            }

            Request filtered = fc.getRequest();
            if (filtered != request) {
                try {
                    filtered = StoreCookies.rebind(filtered, request, cookieStore);
                } catch (Exception e) {
                    fc.getAsyncHandler().onThrowable(e);
                    return new ListenableFuture.CompletedFailure<>("Failed to set cookies of request", e);
                } catch (Error e) {
                    fc.getAsyncHandler().onThrowable(e);
                    throw e;
                }
            }
            return execute(filtered, fc.getAsyncHandler());
        }
    }

    @Override
    public <T> ListenableFuture<T> executeRequest(RequestBuilder requestBuilder, AsyncHandler<T> handler) {
        return executeRequest(requestBuilder.build(), handler);
    }

    @Override
    public ListenableFuture<Response> executeRequest(Request request) {
        return executeRequest(request, new AsyncCompletionHandlerBase());
    }

    @Override
    public ListenableFuture<Response> executeRequest(RequestBuilder requestBuilder) {
        return executeRequest(requestBuilder.build());
    }

    private <T> ListenableFuture<T> execute(Request request, final AsyncHandler<T> asyncHandler) {
        try {
            return requestSender.sendRequest(request, asyncHandler, null);
        } catch (Exception e) {
            asyncHandler.onThrowable(e);
            return new ListenableFuture.CompletedFailure<>(e);
        } catch (Error e) {
            asyncHandler.onThrowable(e);
            throw e;
        }
    }

    private static <T> FilterContext<T> applyRangeOffset(FilterContext<T> fc) {
        Request request = fc.getRequest();
        if (fc.getAsyncHandler() instanceof RequestRangeAdjuster) {
            request = ((RequestRangeAdjuster) fc.getAsyncHandler()).adjustRequestRange(request);
        }

        if (request.getRangeOffset() != 0) {
            request = withRangeHeader(request, "bytes=" + request.getRangeOffset() + '-');
        }
        return new FilterContext.FilterContextBuilder<>(fc).request(request).build();
    }

    /**
     * Returns the request with its Range header replaced by {@code range}. A {@link DefaultRequest} is copied as
     * {@link Request#toBuilder()} copies it, but with URL encoding disabled, so its URI is kept as the request carries
     * it: {@code toBuilder()} encodes it again, which changes one built with URL encoding disabled. Any other
     * {@link Request} goes through {@link Request#toBuilder()}, as it may override what the builder copies.
     */
    static Request withRangeHeader(Request request, String range) {
        RequestBuilder builder = request.getClass() == DefaultRequest.class
                ? new RequestBuilder(request, true, false) : request.toBuilder();
        return builder.setHeader(RANGE, range).build();
    }

    public ChannelPool getChannelPool() {
        return channelManager.getChannelPool();
    }

    public EventLoopGroup getEventLoopGroup() {
        return channelManager.getEventLoopGroup();
    }

    @Override
    public ClientStats getClientStats() {
        return channelManager.getClientStats();
    }

    @Override
    public void flushChannelPoolPartitions(Predicate<Object> predicate) {
        getChannelPool().flushPartitions(predicate);
    }

    protected BoundRequestBuilder requestBuilder(String method, String url) {
        return new BoundRequestBuilder(this, method, config.isDisableUrlEncodingForBoundRequests()).setUrl(url).setSignatureCalculator(signatureCalculator);
    }

    protected BoundRequestBuilder requestBuilder(Request prototype) {
        return new BoundRequestBuilder(this, prototype).setSignatureCalculator(signatureCalculator);
    }

    @Override
    public AsyncHttpClientConfig getConfig() {
        return config;
    }
}
