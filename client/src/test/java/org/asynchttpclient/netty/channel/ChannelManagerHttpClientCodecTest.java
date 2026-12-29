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
package org.asynchttpclient.netty.channel;

import io.github.nettyplus.leakdetector.junit.NettyLeakDetectorExtension;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.CharsetUtil;
import io.netty.util.HashedWheelTimer;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.Timer;
import org.asynchttpclient.uri.Uri;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;

import static org.asynchttpclient.Dsl.config;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Decodes responses through the {@link HttpClientCodec} that {@link ChannelManager} builds from the client config,
 * reached through the public tunnel upgrade, with response header validation on and off.
 */
@ExtendWith(NettyLeakDetectorExtension.class)
class ChannelManagerHttpClientCodecTest {

    private static Timer timer;
    private static ChannelManager validating;
    private static ChannelManager nonValidating;

    private final List<Object> decoded = new ArrayList<>();
    private EmbeddedChannel channel;

    @BeforeAll
    static void startManagers() {
        timer = new HashedWheelTimer();
        validating = new ChannelManager(config().setValidateResponseHeaders(true).build(), timer);
        nonValidating = new ChannelManager(config().setValidateResponseHeaders(false).build(), timer);
    }

    @AfterAll
    static void stopManagers() {
        if (validating != null) {
            validating.close();
        }
        if (nonValidating != null) {
            nonValidating.close();
        }
        if (timer != null) {
            timer.stop();
        }
    }

    @AfterEach
    void tearDown() {
        decoded.forEach(ReferenceCountUtil::release);
        if (channel != null) {
            channel.finishAndReleaseAll();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void fixedLengthResponseEndsWithEmptyMutableTrailers(boolean validate) {
        decode(validate, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok");

        assertEquals(2, decoded.size());
        assertTrue(response().decoderResult().isSuccess());
        LastHttpContent last = assertInstanceOf(LastHttpContent.class, decoded.get(1));
        assertEquals("ok", last.content().toString(CharsetUtil.US_ASCII));
        HttpHeaders trailers = last.trailingHeaders();
        assertTrue(trailers.isEmpty());
        for (int i = 0; i < 20; i++) {
            trailers.add("x-trailer-" + i, String.valueOf(i));
        }
        assertEquals(20, trailers.size());
        assertEquals("7", trailers.get("x-trailer-7"));
        assertProhibitedTrailerName(validate, trailers);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void eachFixedLengthResponseGetsItsOwnTrailers(boolean validate) {
        decode(validate, "HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\na"
                + "HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\nb");

        assertEquals(4, decoded.size());
        HttpHeaders first = ((LastHttpContent) decoded.get(1)).trailingHeaders();
        HttpHeaders second = ((LastHttpContent) decoded.get(3)).trailingHeaders();
        assertNotSame(first, second);
        first.add("x-trailer", "first");
        assertTrue(second.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void chunkedResponseWithoutTrailersEndsWithEmptyLastContent(boolean validate) {
        decode(validate, "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nok\r\n0\r\n\r\n");

        assertEquals(3, decoded.size());
        assertEquals("ok", ((HttpContent) decoded.get(1)).content().toString(CharsetUtil.US_ASCII));
        assertSame(LastHttpContent.EMPTY_LAST_CONTENT, decoded.get(2));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void chunkedResponseTrailersAreDecoded(boolean validate) {
        decode(validate, "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nok\r\n0\r\n"
                + "x-checksum: abc\r\nx-count: 2\r\nContent-Length: 9\r\nx-checksum: def\r\n\r\n");

        assertEquals(3, decoded.size());
        LastHttpContent last = assertInstanceOf(LastHttpContent.class, decoded.get(2));
        assertTrue(last.decoderResult().isSuccess());
        HttpHeaders trailers = last.trailingHeaders();
        assertEquals(3, trailers.size());
        assertEquals(List.of("abc", "def"), trailers.getAll("x-checksum"));
        assertEquals("2", trailers.get("x-count"));
        trailers.add("x-added", "1");
        assertEquals("1", trailers.get("x-added"));
        assertProhibitedTrailerName(validate, trailers);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void invalidTrailerValueFollowsHeaderValidation(boolean validate) {
        decode(validate, "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nok\r\n0\r\n"
                + "x-bad: a\u0001b\r\n\r\n");

        LastHttpContent last = assertInstanceOf(LastHttpContent.class, decoded.get(decoded.size() - 1));
        if (validate) {
            assertTrue(last.decoderResult().isFailure());
        } else {
            assertTrue(last.decoderResult().isSuccess());
            assertEquals("a\u0001b", last.trailingHeaders().get("x-bad"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void invalidResponseHeaderFollowsHeaderValidation(boolean validate) {
        decode(validate, "HTTP/1.1 200 OK\r\nx-bad: a\u0001b\r\nContent-Length: 0\r\n\r\n");

        HttpResponse response = response();
        if (validate) {
            assertTrue(response.decoderResult().isFailure());
        } else {
            assertTrue(response.decoderResult().isSuccess());
            assertEquals("a\u0001b", response.headers().get("x-bad"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void malformedStatusLineGivesAFailedFullResponse(boolean validate) {
        decode(validate, "HTTP/1.1 abc OK\r\nContent-Length: 0\r\n\r\n");

        FullHttpResponse response = assertInstanceOf(FullHttpResponse.class, decoded.get(0));
        assertTrue(response.decoderResult().isFailure());
        assertTrue(response.trailingHeaders().isEmpty());
        response.trailingHeaders().add("x-trailer", "1");
        assertEquals("1", response.trailingHeaders().get("x-trailer"));
    }

    private void decode(boolean validate, String wire) {
        channel = new EmbeddedChannel();
        channel.pipeline().addLast(ChannelManager.AHC_HTTP_HANDLER, new ChannelInboundHandlerAdapter());
        (validate ? validating : nonValidating)
                .updatePipelineForHttpTunneling(channel.pipeline(), Uri.create("http://localhost/"), false);
        channel.pipeline().remove(ChannelManager.AHC_HTTP_HANDLER);
        assertInstanceOf(HttpClientCodec.class, channel.pipeline().get(ChannelManager.HTTP_CLIENT_CODEC));

        channel.writeInbound(Unpooled.copiedBuffer(wire, CharsetUtil.ISO_8859_1));
        for (Object msg; (msg = channel.readInbound()) != null; ) {
            decoded.add(msg);
        }
    }

    private HttpResponse response() {
        return assertInstanceOf(HttpResponse.class, decoded.get(0));
    }

    private static void assertProhibitedTrailerName(boolean validate, HttpHeaders trailers) {
        if (validate) {
            assertThrows(IllegalArgumentException.class, () -> trailers.add("content-length", "1"));
        } else {
            assertDoesNotThrow(() -> trailers.add("content-length", "1"));
        }
    }
}
