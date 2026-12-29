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

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpRequest;
import org.asynchttpclient.DefaultAsyncHttpClientConfig;
import org.asynchttpclient.Request;
import org.asynchttpclient.RequestBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.charset.Charset;
import java.util.stream.Stream;

import static io.netty.handler.codec.http.HttpHeaderNames.CONTENT_LENGTH;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * With a caller's {@code Content-Length} header, the check before a connection is taken encodes a String body, and
 * the request built for the same attempt sends those bytes rather than encoding the String again.
 */
public class NettyRequestFactoryStringBodyReuseTest {

    private final NettyRequestFactory factory = new NettyRequestFactory(new DefaultAsyncHttpClientConfig.Builder().build());

    static Stream<Arguments> bodies() {
        return Stream.of(
                Arguments.of("{\"id\":12345,\"name\":\"value\"}", UTF_8),
                Arguments.of("\u043f\u0440\u0438\u0432\u0435\u0442 \u4e2d\u6587 \ud83d\ude00", UTF_8),
                Arguments.of("caf\u00e9 \u00e4\u00f6\u00fc", ISO_8859_1));
    }

    @ParameterizedTest
    @MethodSource("bodies")
    public void checkedBytesAreTheBodySent(String text, Charset charset) {
        byte[] expected = text.getBytes(charset);
        Request request = post(text, charset).setHeader(CONTENT_LENGTH, expected.length).build();

        byte[] checked = NettyRequestFactory.checkContentLength(request);
        assertArrayEquals(expected, checked);

        NettyRequest nettyRequest = factory.newNettyRequest(request, false, null, null, null, checked);
        try {
            HttpRequest httpRequest = nettyRequest.getHttpRequest();
            ByteBuf content = assertInstanceOf(DefaultFullHttpRequest.class, httpRequest).content();
            assertSame(checked, content.array());
            assertArrayEquals(expected, ByteBufUtil.getBytes(content));
            assertEquals(String.valueOf(expected.length), httpRequest.headers().get(CONTENT_LENGTH));
        } finally {
            nettyRequest.release();
        }
    }

    @ParameterizedTest
    @MethodSource("bodies")
    public void requestBuiltWithoutCheckedBytesSendsTheSameBytes(String text, Charset charset) {
        byte[] expected = text.getBytes(charset);
        Request request = post(text, charset).setHeader(CONTENT_LENGTH, expected.length).build();

        NettyRequest nettyRequest = factory.newNettyRequest(request, false, null, null, null);
        try {
            HttpRequest httpRequest = nettyRequest.getHttpRequest();
            assertArrayEquals(expected, ByteBufUtil.getBytes(assertInstanceOf(DefaultFullHttpRequest.class, httpRequest).content()));
        } finally {
            nettyRequest.release();
        }
    }

    @Test
    public void nothingIsEncodedWithoutAContentLengthHeader() {
        assertNull(NettyRequestFactory.checkContentLength(post("body", UTF_8).build()));
    }

    @Test
    public void nothingIsEncodedForAConnect() {
        Request request = new RequestBuilder("CONNECT").setUrl("http://localhost/").setBody("body")
                .setHeader(CONTENT_LENGTH, 4).build();
        assertNull(NettyRequestFactory.checkContentLength(request));
    }

    @Test
    public void nothingIsReturnedForABodyThatIsNotAString() {
        Request request = new RequestBuilder("POST").setUrl("http://localhost/").setBody(new byte[]{1, 2, 3})
                .setHeader(CONTENT_LENGTH, 3).build();
        assertNull(NettyRequestFactory.checkContentLength(request));
    }

    private static RequestBuilder post(String text, Charset charset) {
        return new RequestBuilder("POST").setUrl("http://localhost/").setCharset(charset).setBody(text);
    }
}
