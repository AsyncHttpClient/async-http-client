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

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.HashedWheelTimer;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.Timer;
import org.asynchttpclient.netty.channel.ChannelManager;
import org.asynchttpclient.uri.Uri;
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

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import static org.asynchttpclient.Dsl.config;

/**
 * Decodes one small HTTP/1.1 response per operation through the {@code HttpClientCodec} that
 * {@link ChannelManager} builds from the default client config, reached through the public tunnel upgrade, and
 * releases what the codec emits.
 * <p>
 * Run with: {@code /tmp/run-jmh.sh Http1ResponseDecodeBenchmark -prof gc -f 1 -wi 3 -i 5}
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class Http1ResponseDecodeBenchmark {

    private static final String BODY = "{\"id\":\"1\",\"price\":0.42}";

    @Param({"fixed", "chunked"})
    public String framing;

    private Timer timer;
    private ChannelManager channelManager;
    private EmbeddedChannel channel;
    private ByteBuf wire;

    @Setup(Level.Trial)
    public void setup() {
        timer = new HashedWheelTimer();
        channelManager = new ChannelManager(config().build(), timer);
        channel = new EmbeddedChannel();
        channel.pipeline().addLast(ChannelManager.AHC_HTTP_HANDLER, new ChannelInboundHandlerAdapter());
        channelManager.updatePipelineForHttpTunneling(channel.pipeline(), Uri.create("http://localhost/"), false);
        channel.pipeline().remove(ChannelManager.AHC_HTTP_HANDLER);

        String head = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n";
        String response = "fixed".equals(framing)
                ? head + "Content-Length: " + BODY.length() + "\r\n\r\n" + BODY
                : head + "Transfer-Encoding: chunked\r\n\r\n" + Integer.toHexString(BODY.length()) + "\r\n"
                        + BODY + "\r\n0\r\n\r\n";
        wire = Unpooled.directBuffer().writeBytes(response.getBytes(StandardCharsets.US_ASCII));
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        channel.finishAndReleaseAll();
        wire.release();
        channelManager.close();
        timer.stop();
    }

    @Benchmark
    public int decodeResponse() {
        channel.writeInbound(wire.retainedDuplicate());
        int messages = 0;
        for (Object msg; (msg = channel.readInbound()) != null; ) {
            messages++;
            ReferenceCountUtil.release(msg);
        }
        return messages;
    }
}
