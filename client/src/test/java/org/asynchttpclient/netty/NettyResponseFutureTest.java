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
package org.asynchttpclient.netty;

import io.netty.channel.embedded.EmbeddedChannel;
import org.asynchttpclient.AsyncHandler;
import org.asynchttpclient.Request;
import org.asynchttpclient.channel.ChannelPoolPartitioning;
import org.asynchttpclient.netty.timeout.TimeoutsHolder;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.asynchttpclient.Dsl.get;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class NettyResponseFutureTest {

    @Test
    public void testCancel() {
        AsyncHandler<?> asyncHandler = mock(AsyncHandler.class);
        NettyResponseFuture<?> nettyResponseFuture = new NettyResponseFuture<>(null, asyncHandler, null, 3, null, null, null);
        boolean result = nettyResponseFuture.cancel(false);
        verify(asyncHandler).onThrowable(any());
        assertTrue(result, "Cancel should return true if the Future was cancelled successfully");
        assertTrue(nettyResponseFuture.isCancelled(), "isCancelled should return true for a cancelled Future");
    }

    @Test
    public void testCancelOnAlreadyCancelled() {
        AsyncHandler<?> asyncHandler = mock(AsyncHandler.class);
        NettyResponseFuture<?> nettyResponseFuture = new NettyResponseFuture<>(null, asyncHandler, null, 3, null, null, null);
        nettyResponseFuture.cancel(false);
        boolean result = nettyResponseFuture.cancel(false);
        assertFalse(result, "cancel should return false for an already cancelled Future");
        assertTrue(nettyResponseFuture.isCancelled(), "isCancelled should return true for a cancelled Future");
    }

    @Test
    public void cancelAfterCompletionReturnsFalseAndDoesNotNotifyOnThrowable() throws Exception {
        @SuppressWarnings("unchecked")
        AsyncHandler<Object> asyncHandler = mock(AsyncHandler.class);
        Object value = new Object();
        when(asyncHandler.onCompleted()).thenReturn(value);
        NettyResponseFuture<?> future = new NettyResponseFuture<>(null, asyncHandler, null, 3, null, null, null);

        future.done();

        assertFalse(future.cancel(true), "cancel should return false once the request has completed");
        assertFalse(future.isCancelled(), "a completed Future must not become cancelled");
        verify(asyncHandler, never()).onThrowable(any());
        assertSame(value, future.get());
    }

    @Test
    public void cancelAfterAbortReturnsFalseAndDoesNotNotifyOnThrowableAgain() {
        AsyncHandler<?> asyncHandler = mock(AsyncHandler.class);
        NettyResponseFuture<?> future = new NettyResponseFuture<>(null, asyncHandler, null, 3, null, null, null);
        RuntimeException cause = new RuntimeException("abort");

        future.abort(cause);

        assertFalse(future.cancel(true), "cancel should return false once the request has aborted");
        assertFalse(future.isCancelled(), "an aborted Future must not become cancelled");
        verify(asyncHandler, times(1)).onThrowable(cause);
    }

    @Test
    public void cancelRacingCompletionNotifiesExactlyOneTerminalCallback() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 200; i++) {
                AtomicInteger completed = new AtomicInteger();
                AtomicInteger throwable = new AtomicInteger();
                @SuppressWarnings("unchecked")
                AsyncHandler<Object> asyncHandler = mock(AsyncHandler.class);
                when(asyncHandler.onCompleted()).thenAnswer(ignored -> {
                    completed.incrementAndGet();
                    return null;
                });
                doAnswer(ignored -> {
                    throwable.incrementAndGet();
                    return null;
                }).when(asyncHandler).onThrowable(any());
                NettyResponseFuture<?> future = new NettyResponseFuture<>(null, asyncHandler, null, 3, null, null, null);
                CountDownLatch start = new CountDownLatch(1);

                Future<Boolean> cancel = executor.submit(() -> {
                    start.await();
                    return future.cancel(true);
                });
                Future<?> done = executor.submit(() -> {
                    start.await();
                    future.done();
                    return null;
                });
                start.countDown();

                boolean cancelled = cancel.get(10, TimeUnit.SECONDS);
                done.get(10, TimeUnit.SECONDS);
                assertEquals(1, completed.get() + throwable.get(),
                        "handler must be told exactly one of onCompleted/onThrowable");
                assertEquals(cancelled, throwable.get() == 1,
                        "cancel must return true exactly when it wins the terminal race");
                assertEquals(cancelled, future.isCancelled());
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void testGetContentThrowsCancellationExceptionIfCancelled() throws Exception {
        AsyncHandler<?> asyncHandler = mock(AsyncHandler.class);
        NettyResponseFuture<?> nettyResponseFuture = new NettyResponseFuture<>(null, asyncHandler, null, 3, null, null, null);
        nettyResponseFuture.cancel(false);
        assertThrows(CancellationException.class, () -> nettyResponseFuture.get(), "A CancellationException must have occurred by now as 'cancel' was called before 'get'");
    }

    @Test
    public void testGet() throws Exception {
        @SuppressWarnings("unchecked")
        AsyncHandler<Object> asyncHandler = mock(AsyncHandler.class);
        Object value = new Object();
        when(asyncHandler.onCompleted()).thenReturn(value);
        NettyResponseFuture<?> nettyResponseFuture = new NettyResponseFuture<>(null, asyncHandler, null, 3, null, null, null);
        nettyResponseFuture.done();
        Object result = nettyResponseFuture.get();
        assertEquals(value, result, "The Future should return the value given by asyncHandler#onCompleted");
    }

    @Test
    public void testGetThrowsExceptionThrownByAsyncHandler() throws Exception {
        AsyncHandler<?> asyncHandler = mock(AsyncHandler.class);
        when(asyncHandler.onCompleted()).thenThrow(new RuntimeException());
        NettyResponseFuture<?> nettyResponseFuture = new NettyResponseFuture<>(null, asyncHandler, null, 3, null, null, null);
        nettyResponseFuture.done();
        assertThrows(ExecutionException.class, () -> nettyResponseFuture.get(),
                "An ExecutionException must have occurred by now as asyncHandler threw an exception in 'onCompleted'");
    }

    @Test
    public void testGetThrowsExceptionOnAbort() throws Exception {
        AsyncHandler<?> asyncHandler = mock(AsyncHandler.class);
        NettyResponseFuture<?> nettyResponseFuture = new NettyResponseFuture<>(null, asyncHandler, null, 3, null, null, null);
        nettyResponseFuture.abort(new RuntimeException());
        assertThrows(ExecutionException.class, () -> nettyResponseFuture.get(),
                "An ExecutionException must have occurred by now as 'abort' was called before 'get'");
    }

    @Test
    public void abortDeactivatesResponseBodyControlBeforeOnThrowable() {
        assertTerminalDeactivatesResponseBodyControl(future -> future.abort(new RuntimeException("abort")));
    }

    @Test
    public void cancelDeactivatesResponseBodyControlBeforeOnThrowable() {
        assertTerminalDeactivatesResponseBodyControl(future -> assertTrue(future.cancel(false)));
    }

    @Test
    public void abortNotifiesTheHandlerBeforeCompletingTheFuture() {
        AsyncHandler<?> asyncHandler = mock(AsyncHandler.class);
        NettyResponseFuture<?> future = new NettyResponseFuture<>(null, asyncHandler, null, 3, null, null, null);
        AtomicReference<Boolean> doneWhenNotified = new AtomicReference<>();
        doAnswer(ignored -> {
            doneWhenNotified.set(future.toCompletableFuture().isDone());
            return null;
        }).when(asyncHandler).onThrowable(any());

        RuntimeException cause = new RuntimeException("abort");
        future.abort(cause);

        assertEquals(Boolean.FALSE, doneWhenNotified.get(),
                "onThrowable must run before the future completes, or a caller released by get() sees a handler that was never told");
        assertSame(cause, assertThrows(ExecutionException.class, future::get).getCause());
    }

    @Test
    public void completionCancelsTheTimeoutsOnce() {
        AsyncHandler<?> asyncHandler = mock(AsyncHandler.class);
        NettyResponseFuture<?> future = new NettyResponseFuture<>(null, asyncHandler, null, 3, null, null, null);
        TimeoutsHolder timeoutsHolder = mock(TimeoutsHolder.class);
        future.setTimeoutsHolder(timeoutsHolder);

        future.cancelTimeouts();
        future.done();

        verify(timeoutsHolder, times(1)).cancel();
        assertNull(future.getTimeoutsHolder());
    }

    @Test
    public void basePartitionKeyIsMemoizedAndInvalidatedOnTargetChange() {
        AsyncHandler<?> asyncHandler = mock(AsyncHandler.class);
        Request reqA = get("http://hosta.example/").build();
        ChannelPoolPartitioning partitioning = reqA.getChannelPoolPartitioning();
        NettyResponseFuture<?> future = new NettyResponseFuture<>(reqA, asyncHandler, null, 3, partitioning, null, null);

        Object k1 = future.basePartitionKey();
        Object k2 = future.basePartitionKey();
        // Memoized: repeat calls return the SAME instance (previously each call allocated a fresh key).
        assertSame(k1, k2, "base partition key must be memoized (same instance on repeat calls)");
        // ...and it equals a fresh computation for the same target, so behavior is unchanged.
        assertEquals(partitioning.getPartitionKey(reqA.getUri(), reqA.getVirtualHost(), null), k1,
                "memoized key must equal a fresh computation for the current target");

        // Changing the target host must invalidate the memo and yield the new host's key — otherwise a
        // redirect could reuse a pooled connection to the wrong host.
        Request reqB = get("http://hostb.example/").build();
        future.setTargetRequest(reqB);
        Object k3 = future.basePartitionKey();
        assertNotEquals(k1, k3, "changing the target host must invalidate the memo and yield a different key");
        assertEquals(partitioning.getPartitionKey(reqB.getUri(), reqB.getVirtualHost(), null), k3,
                "after setTargetRequest the key must match a fresh computation for the new target");
    }

    private static void assertTerminalDeactivatesResponseBodyControl(Consumer<NettyResponseFuture<?>> terminate) {
        AtomicReference<NettyResponseBodyControl> retainedControl = new AtomicReference<>();
        AtomicInteger suspensionEnded = new AtomicInteger();
        AtomicInteger cancellationActions = new AtomicInteger();
        AsyncHandler<?> asyncHandler = mock(AsyncHandler.class);
        doAnswer(ignored -> {
            retainedControl.get().cancel();
            return null;
        }).when(asyncHandler).onThrowable(any());

        NettyResponseFuture<?> future = new NettyResponseFuture<>(
                null, asyncHandler, null, 3, null, null, null);
        EmbeddedChannel channel = new EmbeddedChannel();
        try {
            NettyResponseBodyControl control = NettyResponseBodyControl.create(
                    future,
                    channel,
                    () -> { },
                    suspensionEnded::incrementAndGet,
                    () -> { },
                    ignored -> cancellationActions.incrementAndGet());
            retainedControl.set(control);
            control.suspend();
            assertTrue(NettyResponseBodyControl.isSuspended(future));

            terminate.accept(future);
            channel.runPendingTasks();

            assertNull(future.responseBodyControl());
            assertFalse(NettyResponseBodyControl.isSuspended(future));
            assertEquals(1, suspensionEnded.get());
            assertEquals(0, cancellationActions.get(),
                    "a retained control must be inactive before onThrowable runs");
        } finally {
            channel.finishAndReleaseAll();
        }
    }
    /**
     * abort() logs the whole future, so this rendering is where a credential in the URL would surface.
     */
    @Test
    void toStringDoesNotRenderUserInfo() {
        Request request = get("https://user:pw@example.com:8443/secret?token=abc").build();
        NettyResponseFuture<?> future = new NettyResponseFuture<>(request, mock(AsyncHandler.class), null, 3,
                ChannelPoolPartitioning.PerHostChannelPoolPartitioning.INSTANCE, null, null);

        String rendered = future.toString();
        assertFalse(rendered.contains("user:pw"), rendered);
        assertTrue(rendered.contains("https://example.com:8443/secret?token=abc"), rendered);
    }

}
