/*
 *    Copyright (c) 2026 AsyncHttpClient Project. All rights reserved.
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
package org.asynchttpclient.bench;

import io.netty.channel.Channel;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultChannelPromise;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.EventExecutor;
import org.asynchttpclient.AsyncCompletionHandler;
import org.asynchttpclient.AsyncHandler;
import org.asynchttpclient.Request;
import org.asynchttpclient.RequestBuilder;
import org.asynchttpclient.Response;
import org.asynchttpclient.channel.ChannelPoolPartitioning.PerHostChannelPoolPartitioning;
import org.asynchttpclient.netty.NettyResponseFuture;
import org.asynchttpclient.netty.channel.ConnectionSemaphore;
import org.asynchttpclient.netty.channel.NoopConnectionSemaphore;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The connection-permit bookkeeping a new connection pays with the default unlimited limits, where the
 * semaphore is {@link NoopConnectionSemaphore}. {@code noopPermit} mirrors what that path did:
 * {@code NettyRequestSender.isOnEventLoop} walking an event loop group from the caller thread,
 * {@code acquirePartitionLockLazily}, and {@code NettyConnectListener.onSuccess} taking the key, allocating
 * the permit holder and two release callbacks, setting the channel attribute and adding the close listener,
 * which runs when the connection closes. {@code noPermit} is the same connection without a semaphore.
 * Both build the response future and a fresh close future, which every new connection has anyway.
 *
 * <p>{@code noopPermit} is a copy of code that production no longer runs for the no-op semaphore, kept to
 * compare against. It is not updated with the code it was copied from, so it will drift from it.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class ConnectionPermitBenchmark {

    private static final AttributeKey<Runnable> PERMIT_RELEASE = AttributeKey.valueOf("permitRelease");

    /** Event loops in the client's group; the default is twice the available processors. */
    @Param({"8", "32"})
    public int eventLoops;

    private EventLoopGroup group;
    private Channel channel;
    private Request request;
    private AsyncHandler<Object> handler;
    private final ConnectionSemaphore noop = new NoopConnectionSemaphore();

    @Setup(Level.Trial)
    public void setup() {
        group = new NioEventLoopGroup(eventLoops);
        channel = new EmbeddedChannel();
        request = new RequestBuilder().setUrl("http://api.example.com/v1/items").build();
        handler = new AsyncCompletionHandler<Object>() {
            @Override
            public Object onCompleted(Response response) {
                return null;
            }
        };
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        channel.close();
        group.shutdownGracefully(0, 0, TimeUnit.SECONDS).syncUninterruptibly();
    }

    @Benchmark
    public Object noopPermit() throws IOException {
        NettyResponseFuture<Object> future = newFuture(noop);
        future.acquirePartitionLockLazily(isOnEventLoop());

        ConnectionSemaphore semaphore = noop;
        Object partitionKeyLock = future.takePartitionKeyLock();
        AtomicReference<Object> permit = new AtomicReference<>(partitionKeyLock);
        ChannelPromise closeFuture = new DefaultChannelPromise(channel);
        if (partitionKeyLock != null) {
            channel.attr(PERMIT_RELEASE).set(() -> releasePermitOnce(semaphore, permit));
            closeFuture.addListener(f -> releasePermitOnce(semaphore, permit));
        }
        closeFuture.setSuccess();
        return future;
    }

    @Benchmark
    public Object noPermit() throws IOException {
        NettyResponseFuture<Object> future = newFuture(null);
        ChannelPromise closeFuture = new DefaultChannelPromise(channel);
        closeFuture.setSuccess();
        return future;
    }

    /** The group walk alone, as a caller thread pays it: no loop matches, so every one is visited. */
    @Benchmark
    public boolean isOnEventLoop() {
        for (EventExecutor executor : group) {
            if (executor.inEventLoop()) {
                return true;
            }
        }
        return false;
    }

    private NettyResponseFuture<Object> newFuture(ConnectionSemaphore semaphore) {
        return new NettyResponseFuture<>(request, handler, null, 0, PerHostChannelPoolPartitioning.INSTANCE, semaphore, null);
    }

    private static void releasePermitOnce(ConnectionSemaphore semaphore, AtomicReference<Object> permit) {
        Object partitionKeyLock = permit.getAndSet(null);
        if (partitionKeyLock != null) {
            semaphore.releaseChannelLock(partitionKeyLock);
        }
    }
}
