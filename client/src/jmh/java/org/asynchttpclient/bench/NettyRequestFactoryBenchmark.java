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

import org.asynchttpclient.AsyncHttpClientConfig;
import org.asynchttpclient.DefaultAsyncHttpClientConfig;
import org.asynchttpclient.Request;
import org.asynchttpclient.RequestBuilder;
import org.asynchttpclient.netty.request.NettyRequest;
import org.asynchttpclient.netty.request.NettyRequestFactory;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;

import java.lang.reflect.Constructor;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * Builds the Netty request for a GET and for a POST with a small byte[] body, both sent as a single full message.
 * Run the same benchmark before and after a change to {@link NettyRequestFactory#newNettyRequest}.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class NettyRequestFactoryBenchmark {

    @Param({"get", "post"})
    public String kind;

    private NettyRequestFactory factory;
    private Request request;

    @Setup(Level.Trial)
    public void setup() throws ReflectiveOperationException {
        Constructor<NettyRequestFactory> constructor = NettyRequestFactory.class.getDeclaredConstructor(AsyncHttpClientConfig.class);
        constructor.setAccessible(true);
        factory = constructor.newInstance(new DefaultAsyncHttpClientConfig.Builder().build());
        RequestBuilder builder = new RequestBuilder("get".equals(kind) ? "GET" : "POST")
                .setUrl("http://www.example.com/api/items?id=12345")
                .addHeader("Accept", "application/json");
        if ("post".equals(kind)) {
            builder.setBody("{\"id\":12345,\"name\":\"value\"}".getBytes(UTF_8));
        }
        request = builder.build();
    }

    @Benchmark
    public NettyRequest newNettyRequest() {
        return factory.newNettyRequest(request, false, null, null, null);
    }
}
