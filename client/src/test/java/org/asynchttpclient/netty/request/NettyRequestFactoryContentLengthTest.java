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

import org.asynchttpclient.Param;
import org.asynchttpclient.Request;
import org.asynchttpclient.RequestBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

import static io.netty.handler.codec.http.HttpHeaderNames.CONTENT_LENGTH;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_16;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.asynchttpclient.util.HttpUtils.urlEncodeFormParams;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The preflight check of a caller's {@code Content-Length} header counts the length of a UTF-8 form body without
 * encoding it. The count must be the length of the bytes the body is built from, and the check must fail as before.
 */
public class NettyRequestFactoryContentLengthTest {

    private static final Charset WINDOWS_1252 = Charset.forName("windows-1252");

    // Every kind of char an encoder treats apart: ASCII, Latin-1, the 2- and 3-byte UTF-8 ranges, a surrogate pair,
    // and unpaired surrogates at either end and next to each other.
    private static final String[] TEXTS = {
            "",
            "plain ascii text",
            "a b&c=d+e%f*g-h.i_j~k",
            "caf\u00e9 cr\u00e8me",
            "\u043f\u0440\u0438\u0432\u0435\u0442",
            "\u20ac \u4e2d\u6587 \uffff",
            "x\ud83d\ude00y",
            "\ud83d\ude00",
            "a\ud800",
            "\ud800a",
            "\udc00",
            "\udc00\ud800",
            "\ud800\ud800\udc00",
            "\ud800\udc00\udc00",
            "\u0000\u007f\u0080\u00ff\u0100\u07ff\u0800",
    };

    @Test
    public void formBodyLengthIsTheLengthOfItsBytes() {
        for (String name : TEXTS) {
            for (String value : TEXTS) {
                assertFormBodyLength(List.of(new Param(name, value)), UTF_8);
                assertFormBodyLength(List.of(new Param(name, null), new Param(value, name)), UTF_8);
            }
        }
        List<String> texts = randomTexts();
        for (int i = 0; i + 1 < texts.size(); i += 2) {
            assertFormBodyLength(List.of(new Param(texts.get(i), texts.get(i + 1)), new Param("k", null)), UTF_8);
        }
    }

    @Test
    public void formBodyLengthOfNoParamsIsZero() {
        assertEquals(0, NettyRequestFactory.formBodyLength(List.of(), UTF_8));
    }

    // Other charsets encode the form, each in its own way: "k=" and the value's bytes as %XX.
    @Test
    public void formBodyLengthOfOtherCharsetsIsTheirEncoding() {
        List<Param> params = List.of(new Param("k", "\u00e9"));
        assertEquals("k=%C3%A9".length(), NettyRequestFactory.formBodyLength(params, UTF_8));
        assertEquals("k=%E9".length(), NettyRequestFactory.formBodyLength(params, ISO_8859_1));
        assertEquals("k=%E9".length(), NettyRequestFactory.formBodyLength(params, WINDOWS_1252));
        assertEquals("k=%3F".length(), NettyRequestFactory.formBodyLength(params, US_ASCII));
        assertEquals("k=%FE%FF%00%E9".length(), NettyRequestFactory.formBodyLength(params, UTF_16));
    }

    @Test
    public void formBodyLengthIsTheLengthOfItsBytesForEveryChar() {
        for (int c = 0; c <= 0xFFFF; c++) {
            String text = String.valueOf((char) c);
            assertFormBodyLength(List.of(new Param(text, text)), UTF_8);
        }
    }

    static Stream<Arguments> bodies() {
        List<Arguments> arguments = new ArrayList<>();
        for (Charset charset : List.of(UTF_8, ISO_8859_1)) {
            for (String text : List.of("ascii body text", "caf\u00e9 \u00e4\u00f6\u00fc")) {
                arguments.add(Arguments.of("string", charset, text));
                arguments.add(Arguments.of("form", charset, text));
            }
        }
        return arguments.stream();
    }

    @ParameterizedTest(name = "{0} {1} {2}")
    @MethodSource("bodies")
    public void matchingContentLengthIsAccepted(String kind, Charset charset, String text) {
        long length = encodedLength(kind, charset, text);
        assertDoesNotThrow(() -> NettyRequestFactory.checkContentLength(request(kind, charset, text, String.valueOf(length))));
    }

    @ParameterizedTest(name = "{0} {1} {2}")
    @MethodSource("bodies")
    public void mismatchingContentLengthIsRejected(String kind, Charset charset, String text) {
        long length = encodedLength(kind, charset, text);
        for (long header : new long[]{0, length - 1, length + 1}) {
            Request request = request(kind, charset, text, String.valueOf(header));
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> NettyRequestFactory.checkContentLength(request));
            assertEquals("Content-Length header " + header + " does not match the body's length " + length, e.getMessage());
        }
    }

    @ParameterizedTest(name = "{0} {1} {2}")
    @MethodSource("bodies")
    public void malformedContentLengthIsRejected(String kind, Charset charset, String text) {
        long length = encodedLength(kind, charset, text);
        for (String header : List.of("+" + length, length + ", " + length, "abc")) {
            Request request = request(kind, charset, text, header);
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> NettyRequestFactory.checkContentLength(request));
            assertEquals("Content-Length header [" + header + "] is not a length", e.getMessage());
        }
    }

    private static void assertFormBodyLength(List<Param> params, Charset charset) {
        assertEquals(urlEncodeFormParams(params, charset).remaining(), NettyRequestFactory.formBodyLength(params, charset),
                () -> charset + " " + params);
    }

    private static long encodedLength(String kind, Charset charset, String text) {
        return "string".equals(kind)
                ? text.getBytes(charset).length
                : urlEncodeFormParams(List.of(new Param("field", text)), charset).remaining();
    }

    private static Request request(String kind, Charset charset, String text, String contentLength) {
        RequestBuilder builder = new RequestBuilder("POST").setUrl("http://localhost/").setCharset(charset);
        if ("string".equals(kind)) {
            builder.setBody(text);
        } else {
            builder.addFormParam("field", text);
        }
        return builder.setHeader(CONTENT_LENGTH, contentLength).build();
    }

    private static List<String> randomTexts() {
        char[] alphabet = {'a', ' ', '&', '*', '~', '\u00e9', '\u0430', '\u20ac', '\ud83d', '\ude00', '\ud800', '\udfff'};
        Random random = new Random(42);
        List<String> texts = new ArrayList<>();
        for (int i = 0; i < 2000; i++) {
            char[] chars = new char[random.nextInt(12)];
            for (int j = 0; j < chars.length; j++) {
                chars[j] = alphabet[random.nextInt(alphabet.length)];
            }
            texts.add(new String(chars));
        }
        return texts;
    }

}
