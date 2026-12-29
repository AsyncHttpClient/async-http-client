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
package org.asynchttpclient;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static io.netty.handler.codec.http.HttpHeaderNames.CONTENT_LENGTH;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.asynchttpclient.Dsl.asyncHttpClient;
import static org.asynchttpclient.Dsl.basicAuthRealm;
import static org.asynchttpclient.Dsl.config;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A String body with a caller's {@code Content-Length} header is encoded once per attempt: the check before a
 * connection is taken encodes it, and the attempt sends those bytes. The charset counts its encoders, and
 * {@code String.getBytes} takes one per call for a charset that is not a standard one.
 */
public class StringBodyContentLengthTest {

    private static final String OK = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n";

    private ServerSocket server;
    private ExecutorService executor;

    @BeforeEach
    public void setUp() throws IOException {
        server = new ServerSocket(0);
        executor = Executors.newSingleThreadExecutor();
    }

    @AfterEach
    public void tearDown() throws IOException {
        executor.shutdownNow();
        server.close();
    }

    static Stream<Arguments> bodies() {
        return Stream.of(
                Arguments.of("{\"id\":12345,\"name\":\"value\"}", UTF_8),
                Arguments.of("\u043f\u0440\u0438\u0432\u0435\u0442 \u4e2d\u6587 \ud83d\ude00", UTF_8),
                Arguments.of("caf\u00e9 \u00e4\u00f6\u00fc", ISO_8859_1));
    }

    @ParameterizedTest
    @MethodSource("bodies")
    public void bodyIsEncodedOnce(String text, Charset charset) throws Exception {
        CountingCharset counting = new CountingCharset(charset);
        byte[] expected = text.getBytes(charset);
        Future<List<Exchange>> exchanges = executor.submit(() -> serve(OK));
        try (AsyncHttpClient client = client(false)) {
            assertEquals(200, post(client, text, counting, expected.length).execute().get(10, SECONDS).getStatusCode());
        }

        List<Exchange> received = exchanges.get(10, SECONDS);
        assertArrayEquals(expected, received.get(0).body);
        assertEquals(1, counting.encoders.get());
    }

    @ParameterizedTest
    @MethodSource("bodies")
    public void redirect307SendsTheBodyAgain(String text, Charset charset) throws Exception {
        CountingCharset counting = new CountingCharset(charset);
        byte[] expected = text.getBytes(charset);
        Future<List<Exchange>> exchanges = executor.submit(() ->
                serve("HTTP/1.1 307 Temporary Redirect\r\nLocation: /next\r\nContent-Length: 0\r\n\r\n", OK));
        try (AsyncHttpClient client = client(true)) {
            assertEquals(200, post(client, text, counting, expected.length).execute().get(10, SECONDS).getStatusCode());
        }

        List<Exchange> received = exchanges.get(10, SECONDS);
        assertEquals("POST /upload HTTP/1.1", received.get(0).requestLine);
        assertArrayEquals(expected, received.get(0).body);
        assertEquals("POST /next HTTP/1.1", received.get(1).requestLine);
        assertArrayEquals(expected, received.get(1).body);
        assertEquals(2, counting.encoders.get());
    }

    @Test
    public void redirect302DropsTheBody() throws Exception {
        CountingCharset counting = new CountingCharset(UTF_8);
        String text = "\u043f\u0440\u0438\u0432\u0435\u0442";
        Future<List<Exchange>> exchanges = executor.submit(() ->
                serve("HTTP/1.1 302 Found\r\nLocation: /next\r\nContent-Length: 0\r\n\r\n", OK));
        try (AsyncHttpClient client = client(true)) {
            assertEquals(200, post(client, text, counting, text.getBytes(UTF_8).length).execute().get(10, SECONDS)
                    .getStatusCode());
        }

        List<Exchange> received = exchanges.get(10, SECONDS);
        assertArrayEquals(text.getBytes(UTF_8), received.get(0).body);
        assertEquals("GET /next HTTP/1.1", received.get(1).requestLine);
        assertFalse(received.get(1).head.toLowerCase(Locale.ROOT).contains("transfer-encoding"), received.get(1).head);
        assertEquals(0, received.get(1).body.length);
        assertEquals(1, counting.encoders.get());
    }

    @ParameterizedTest
    @MethodSource("bodies")
    public void authReplaySendsTheBodyAgain(String text, Charset charset) throws Exception {
        CountingCharset counting = new CountingCharset(charset);
        byte[] expected = text.getBytes(charset);
        Future<List<Exchange>> exchanges = executor.submit(() ->
                serve("HTTP/1.1 401 Unauthorized\r\nWWW-Authenticate: Basic realm=\"test\"\r\nContent-Length: 0\r\n\r\n", OK));
        try (AsyncHttpClient client = client(false)) {
            assertEquals(200, post(client, text, counting, expected.length)
                    .setRealm(basicAuthRealm("user", "secret").setUsePreemptiveAuth(false))
                    .execute()
                    .get(10, SECONDS)
                    .getStatusCode());
        }

        List<Exchange> received = exchanges.get(10, SECONDS);
        assertArrayEquals(expected, received.get(0).body);
        assertTrue(received.get(1).head.toLowerCase(Locale.ROOT).contains("\r\nauthorization: basic "), received.get(1).head);
        assertArrayEquals(expected, received.get(1).body);
        assertEquals(2, counting.encoders.get());
    }

    private BoundRequestBuilder post(AsyncHttpClient client, String text, Charset charset, int length) {
        return client.preparePost("http://localhost:" + server.getLocalPort() + "/upload")
                .setCharset(charset)
                .setBody(text)
                .setHeader(CONTENT_LENGTH, length);
    }

    private static AsyncHttpClient client(boolean followRedirect) {
        return asyncHttpClient(config()
                .setMaxConnections(1)
                .setMaxRequestRetry(0)
                .setFollowRedirect(followRedirect)
                .setRequestTimeout(Duration.ofSeconds(10)));
    }

    // Reads one request with a Content-Length per given response on one connection, and answers it with that response.
    private List<Exchange> serve(String... responses) throws IOException {
        List<Exchange> exchanges = new ArrayList<>();
        try (Socket socket = server.accept()) {
            socket.setSoTimeout(10_000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            for (String response : responses) {
                String head = readHead(in);
                if (head == null) {
                    break;
                }
                int contentLength = 0;
                for (String line : head.split("\r\n")) {
                    if (line.regionMatches(true, 0, "Content-Length:", 0, 15)) {
                        contentLength = Integer.parseInt(line.substring(15).trim());
                    }
                }
                exchanges.add(new Exchange(head, in.readNBytes(contentLength)));
                out.write(response.getBytes(US_ASCII));
                out.flush();
            }
        }
        return exchanges;
    }

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            head.write(b);
            String text = head.toString(US_ASCII);
            if (text.endsWith("\r\n\r\n")) {
                return text;
            }
        }
        return null;
    }

    private static final class Exchange {

        final String head;
        final String requestLine;
        final byte[] body;

        Exchange(String head, byte[] body) {
            this.head = head;
            requestLine = head.substring(0, head.indexOf("\r\n"));
            this.body = body;
        }
    }

    private static final class CountingCharset extends Charset {

        final AtomicInteger encoders = new AtomicInteger();
        private final Charset delegate;

        CountingCharset(Charset delegate) {
            super("x-counting-" + delegate.name(), null);
            this.delegate = delegate;
        }

        @Override
        public boolean contains(Charset cs) {
            return delegate.contains(cs);
        }

        @Override
        public CharsetDecoder newDecoder() {
            return delegate.newDecoder();
        }

        @Override
        public CharsetEncoder newEncoder() {
            encoders.incrementAndGet();
            return delegate.newEncoder();
        }
    }
}
