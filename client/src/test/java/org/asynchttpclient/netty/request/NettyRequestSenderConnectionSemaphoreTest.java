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
package org.asynchttpclient.netty.request;

import io.netty.channel.Channel;
import io.netty.util.AttributeKey;
import org.asynchttpclient.AsyncCompletionHandlerBase;
import org.asynchttpclient.AsyncHttpClient;
import org.asynchttpclient.DefaultAsyncHttpClientConfig;
import org.asynchttpclient.Response;
import org.asynchttpclient.netty.channel.CombinedConnectionSemaphore;
import org.asynchttpclient.netty.channel.ConnectionSemaphore;
import org.asynchttpclient.netty.channel.MaxConnectionSemaphore;
import org.asynchttpclient.netty.channel.NoopConnectionSemaphore;
import org.asynchttpclient.testserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.asynchttpclient.Dsl.asyncHttpClient;
import static org.asynchttpclient.Dsl.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NettyRequestSenderConnectionSemaphoreTest {

    private static final AttributeKey<Runnable> PERMIT_RELEASE = AttributeKey.valueOf("permitRelease");

    private static HttpServer server;

    @BeforeAll
    static void startServer() throws Exception {
        server = new HttpServer();
        server.start();
    }

    @AfterAll
    static void stopServer() throws Exception {
        server.close();
    }

    @Test
    void anUnlimitedConnectionBindsNoPermitRelease() throws Exception {
        assertFalse(newConnectionHoldsAPermitRelease(config()));
    }

    @Test
    void aLimitedConnectionBindsThePermitRelease() throws Exception {
        assertTrue(newConnectionHoldsAPermitRelease(config().setMaxConnectionsPerHost(2)));
    }

    @Test
    void aFactoryReturningNullMeansNoLimit() throws Exception {
        assertNull(NettyRequestSender.newConnectionSemaphore(config().setConnectionSemaphoreFactory(c -> null).build()));
        assertFalse(newConnectionHoldsAPermitRelease(config().setConnectionSemaphoreFactory(c -> null)));
    }

    /**
     * Sends one request on a new connection and reports whether that connection carries the permit release
     * that NettyConnectListener binds to it, read when the connection is offered back to the pool.
     */
    private static boolean newConnectionHoldsAPermitRelease(DefaultAsyncHttpClientConfig.Builder config) throws Exception {
        AtomicReference<Boolean> bound = new AtomicReference<>();
        server.enqueueOk();
        try (AsyncHttpClient client = asyncHttpClient(config)) {
            Response response = client.prepareGet(server.getHttpUrl()).execute(new AsyncCompletionHandlerBase() {
                @Override
                public void onConnectionOffer(Channel connection) {
                    bound.set(connection.attr(PERMIT_RELEASE).get() != null);
                }
            }).get(10, TimeUnit.SECONDS);
            assertEquals(200, response.getStatusCode());
        }
        assertNotNull(bound.get(), "sanity: the connection was offered to the pool");
        return bound.get();
    }

    @Test
    void unlimitedDefaultTakesNoPermits() {
        assertNull(NettyRequestSender.newConnectionSemaphore(config().build()));
    }

    @Test
    void finiteLimitsKeepTheirSemaphore() {
        assertInstanceOf(MaxConnectionSemaphore.class,
                NettyRequestSender.newConnectionSemaphore(config().setMaxConnections(10).build()));
        assertInstanceOf(CombinedConnectionSemaphore.class,
                NettyRequestSender.newConnectionSemaphore(config().setMaxConnectionsPerHost(2).build()));
    }

    @Test
    void aCustomFactoryKeepsItsSemaphore() {
        ConnectionSemaphore custom = new ConnectionSemaphore() {
            @Override
            public void acquireChannelLock(Object partitionKey) {
            }

            @Override
            public void releaseChannelLock(Object partitionKey) {
            }
        };
        assertSame(custom, NettyRequestSender.newConnectionSemaphore(
                config().setConnectionSemaphoreFactory(c -> custom).build()));
    }

    @Test
    void aNoopSubclassKeepsItsSemaphore() {
        ConnectionSemaphore subclass = new NoopConnectionSemaphore() {
            @Override
            public void releaseChannelLock(Object partitionKey) {
            }
        };
        assertSame(subclass, NettyRequestSender.newConnectionSemaphore(
                config().setConnectionSemaphoreFactory(c -> subclass).build()));
    }
}
