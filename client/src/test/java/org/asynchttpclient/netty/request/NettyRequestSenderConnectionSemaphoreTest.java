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

import org.asynchttpclient.netty.channel.CombinedConnectionSemaphore;
import org.asynchttpclient.netty.channel.ConnectionSemaphore;
import org.asynchttpclient.netty.channel.MaxConnectionSemaphore;
import org.asynchttpclient.netty.channel.NoopConnectionSemaphore;
import org.junit.jupiter.api.Test;

import static org.asynchttpclient.Dsl.config;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class NettyRequestSenderConnectionSemaphoreTest {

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
