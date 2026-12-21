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

import io.netty.buffer.Unpooled;
import org.asynchttpclient.HttpResponseBodyPart;
import org.asynchttpclient.Response;
import org.asynchttpclient.netty.EagerResponseBodyPart;
import org.asynchttpclient.netty.NettyResponseStatus;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.infra.Blackhole;

import java.util.concurrent.TimeUnit;

/**
 * Measures what an {@code AsyncCompletionHandler} spends assembling a {@link Response}: a fresh
 * {@link Response.ResponseBuilder} per request, as each handler has its own, that accumulates the status and
 * {@code parts} non-empty body parts and builds the response. A handler keeps its builder in a field, so the
 * builder is handed to the blackhole to keep it from being scalar-replaced here.
 * <p>
 * {@code 0} is a bodyless response (HEAD, 204, 304), {@code 1} a body that arrives in one read and {@code 3} a
 * body cut into several parts. {@link #buildAndReadBody} also decodes the body as a string.
 * <p>
 * Run with: {@code /tmp/run-jmh.sh ResponseBuilderBenchmark -prof gc -f 1 -wi 3 -i 5}
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class ResponseBuilderBenchmark {

    @Param({"0", "1", "3"})
    public int parts;

    private NettyResponseStatus status;
    private HttpResponseBodyPart[] bodyParts;

    @Setup(Level.Trial)
    public void setup() {
        status = new NettyResponseStatus(null, null, null);
        bodyParts = new HttpResponseBodyPart[parts];
        for (int i = 0; i < parts; i++) {
            byte[] chunk = new byte[64];
            for (int j = 0; j < chunk.length; j++) {
                chunk[j] = (byte) ('a' + (i + j) % 26);
            }
            bodyParts[i] = new EagerResponseBodyPart(Unpooled.wrappedBuffer(chunk), i == parts - 1);
        }
    }

    @Benchmark
    public Response build(Blackhole bh) {
        Response.ResponseBuilder builder = new Response.ResponseBuilder();
        bh.consume(builder);
        builder.accumulate(status);
        for (HttpResponseBodyPart part : bodyParts) {
            builder.accumulate(part);
        }
        return builder.build();
    }

    @Benchmark
    public String buildAndReadBody(Blackhole bh) {
        return build(bh).getResponseBody();
    }
}
