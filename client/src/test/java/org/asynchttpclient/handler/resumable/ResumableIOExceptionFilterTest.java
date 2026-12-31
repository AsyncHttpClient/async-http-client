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
package org.asynchttpclient.handler.resumable;

import org.asynchttpclient.AsyncCompletionHandlerBase;
import org.asynchttpclient.AsyncHttpClient;
import org.asynchttpclient.DefaultAsyncHttpClientConfig;
import org.asynchttpclient.HttpResponseBodyPart;
import org.asynchttpclient.ListenableFuture;
import org.asynchttpclient.Request;
import org.asynchttpclient.Response;
import org.asynchttpclient.filter.FilterContext;
import org.asynchttpclient.filter.IOExceptionFilter;
import org.asynchttpclient.filter.ThrottleRequestFilter;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.asynchttpclient.Dsl.asyncHttpClient;
import static org.asynchttpclient.Dsl.config;
import static org.asynchttpclient.Dsl.get;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class ResumableIOExceptionFilterTest {

    @Test
    public void resumesAfterEveryInterruption() throws Exception {
        assertResumesAfterEveryInterruption(config());
    }

    @Test
    public void resumesAfterEveryInterruptionWhenThrottled() throws Exception {
        assertResumesAfterEveryInterruption(config().addRequestFilter(new ThrottleRequestFilter(1)));
    }

    @Test
    public void resumesFromHandlerOffset() throws Exception {
        try (ServerSocket server = loopbackServer()) {
            assertResumesFromFive(server, get(url(server)).build(), new ResumableAsyncHandler(5));
        }
    }

    @Test
    public void resumesFromHandlerOffsetWithListenerThatCountsFromZero() throws Exception {
        try (ServerSocket server = loopbackServer()) {
            assertResumesFromFive(server, get(url(server)).build(),
                    new ResumableAsyncHandler(5).setResumableListener(new MemoryListener()));
        }
    }

    @Test
    public void resumesFromRangeOffset() throws Exception {
        try (ServerSocket server = loopbackServer()) {
            assertResumesFromFive(server, get(url(server)).setRangeOffset(5).build(),
                    new ResumableAsyncHandler().setResumableListener(new MemoryListener()));
        }
    }

    @Test
    public void resumesFromSavedIndex() throws Exception {
        try (ServerSocket server = loopbackServer()) {
            MapResumableProcessor processor = new MapResumableProcessor();
            processor.put(url(server), 5);
            assertResumesFromFive(server, get(url(server)).build(), new ResumableAsyncHandler(processor));
        }
    }

    @Test
    public void resumesFromListenerLength() throws Exception {
        MemoryListener listener = new MemoryListener();
        listener.onBytesReceived(ByteBuffer.wrap("01234".getBytes(ISO_8859_1)));
        try (ServerSocket server = loopbackServer()) {
            assertResumesFromFive(server, get(url(server)).build(), new ResumableAsyncHandler().setResumableListener(listener));
        }
        assertEquals("0123456789", listener.received.toString("ISO-8859-1"));
    }

    @Test
    public void resumesAfterRedirect() throws Exception {
        try (ServerSocket server = loopbackServer();
             AsyncHttpClient client = asyncHttpClient(config().setFollowRedirect(true)
                     .addIOExceptionFilter(new ResumableIOExceptionFilter()))) {
            ListenableFuture<Response> future = client.prepareGet(url(server)).execute(new ResumableAsyncHandler(5));

            assertEquals("bytes=5-", answer(server, "302 Found\r\nLocation: /other", 0, ""));
            assertEquals("bytes=5-", answer(server, "206 Partial Content", 5, "56"));
            assertEquals("bytes=7-", answer(server, "206 Partial Content", 3, "789"));

            future.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    public void resumesFromMirror() throws Exception {
        IOExceptionFilter useMirror = new IOExceptionFilter() {
            @Override
            public <T> FilterContext<T> filter(FilterContext<T> ctx) {
                Request request = ctx.getRequest().toBuilder().setUrl(ctx.getRequest().getUrl() + "-mirror").build();
                return new FilterContext.FilterContextBuilder<>(ctx).request(request).build();
            }
        };
        try (ServerSocket server = loopbackServer();
             AsyncHttpClient client = asyncHttpClient(config().addIOExceptionFilter(useMirror)
                     .addIOExceptionFilter(new ResumableIOExceptionFilter()))) {
            ListenableFuture<Response> future = client.prepareGet(url(server)).execute(new ResumableAsyncHandler());

            assertNull(answer(server, "200 OK", 10, "0123"));
            assertEquals("bytes=4-", answer(server, "206 Partial Content", 6, "456789"));

            future.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    public void countsFromZeroWhenServerIgnoresRange() throws Exception {
        try (ServerSocket server = loopbackServer();
             AsyncHttpClient client = asyncHttpClient(config().addIOExceptionFilter(new ResumableIOExceptionFilter()))) {
            ListenableFuture<Response> future = client.prepareGet(url(server)).execute(new ResumableAsyncHandler(5));

            assertEquals("bytes=5-", answer(server, "200 OK", 10, ""));
            assertEquals("bytes=5-", answer(server, "200 OK", 10, "012"));
            assertEquals("bytes=3-", answer(server, "206 Partial Content", 7, "3456789"));

            future.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    public void errorStatusKeepsSavedIndexAndUnsatisfiableRangeClearsIt() throws Exception {
        MapResumableProcessor processor = new MapResumableProcessor();
        try (ServerSocket server = loopbackServer(); AsyncHttpClient client = asyncHttpClient(config())) {
            processor.put(url(server), 90);
            ListenableFuture<Response> future = client.prepareGet(url(server)).execute(new ResumableAsyncHandler(processor));
            assertEquals("bytes=90-", answer(server, "503 Service Unavailable", 0, ""));
            assertEquals(503, future.get(10, TimeUnit.SECONDS).getStatusCode());
            assertEquals(Map.of(url(server), 90L), processor.load());

            future = client.prepareGet(url(server)).execute(new ResumableAsyncHandler(processor));
            assertEquals("bytes=90-", answer(server, "416 Range Not Satisfiable", 0, ""));
            assertEquals(416, future.get(10, TimeUnit.SECONDS).getStatusCode());
            assertEquals(Map.of(), processor.load());
        }
    }

    @Test
    public void savedIndexDoesNotCountRepeatedBytes() throws Exception {
        MapResumableProcessor processor = new MapResumableProcessor();
        try (ServerSocket server = loopbackServer(); AsyncHttpClient client = asyncHttpClient(config().setMaxRequestRetry(1))) {
            ListenableFuture<Response> future = client.prepareGet(url(server)).execute(new ResumableAsyncHandler(processor));
            assertNull(answer(server, "200 OK", 10, "0123"));
            assertNull(answer(server, "200 OK", 10, "0123"));
            assertThrows(ExecutionException.class, () -> future.get(10, TimeUnit.SECONDS));
            assertEquals(Map.of(url(server), 4L), processor.load());
        }
    }

    @Test
    public void accumulatedBodyIgnoresSavedIndex() throws Exception {
        MapResumableProcessor processor = new MapResumableProcessor();
        try (ServerSocket server = loopbackServer(); AsyncHttpClient client = asyncHttpClient(config())) {
            processor.put(url(server), 4);
            ListenableFuture<Response> future = client.prepareGet(url(server)).execute(new ResumableAsyncHandler(processor, true));
            assertNull(answer(server, "200 OK", 10, "0123456789"));
            assertEquals("0123456789", future.get(10, TimeUnit.SECONDS).getResponseBody());
        }
    }

    @Test
    public void reusedHandlerStartsNextDownloadFromZero() throws Exception {
        ResumableAsyncHandler handler = new ResumableAsyncHandler();
        try (ServerSocket server = loopbackServer(); AsyncHttpClient client = asyncHttpClient(config())) {
            for (int i = 0; i < 2; i++) {
                ListenableFuture<Response> future = client.prepareGet(url(server)).execute(handler);
                assertNull(answer(server, "200 OK", 4, "0123"));
                future.get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    public void reusedHandlerContinuesAfterAbort() throws Exception {
        ResumableAsyncHandler handler = new ResumableAsyncHandler(5, new AsyncCompletionHandlerBase() {
            private boolean aborted;

            @Override
            public State onBodyPartReceived(HttpResponseBodyPart content) throws Exception {
                super.onBodyPartReceived(content);
                State state = aborted ? State.CONTINUE : State.ABORT;
                aborted = true;
                return state;
            }
        });
        try (ServerSocket server = loopbackServer(); AsyncHttpClient client = asyncHttpClient(config())) {
            ListenableFuture<Response> future = client.prepareGet(url(server)).execute(handler);
            assertEquals("bytes=5-", answer(server, "206 Partial Content", 5, "56"));
            future.get(10, TimeUnit.SECONDS);

            future = client.prepareGet(url(server)).execute(handler);
            assertEquals("bytes=7-", answer(server, "206 Partial Content", 3, "789"));
            future.get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    public void reusedHandlerContinuesAfterErrorStatus() throws Exception {
        ResumableAsyncHandler handler = new ResumableAsyncHandler();
        try (ServerSocket server = loopbackServer();
             AsyncHttpClient client = asyncHttpClient(config().addIOExceptionFilter(new ResumableIOExceptionFilter()))) {
            ListenableFuture<Response> future = client.prepareGet(url(server)).execute(handler);
            assertNull(answer(server, "200 OK", 10, "0123"));
            assertEquals("bytes=4-", answer(server, "503 Service Unavailable", 0, ""));
            assertEquals(503, future.get(10, TimeUnit.SECONDS).getStatusCode());

            future = client.prepareGet(url(server)).execute(handler);
            assertEquals("bytes=4-", answer(server, "206 Partial Content", 6, "456789"));
            future.get(10, TimeUnit.SECONDS);
        }
    }

    private static void assertResumesFromFive(ServerSocket server, Request request, ResumableAsyncHandler handler) throws Exception {
        try (AsyncHttpClient client = asyncHttpClient(config().addIOExceptionFilter(new ResumableIOExceptionFilter()))) {
            ListenableFuture<Response> future = client.executeRequest(request, handler);

            assertEquals("bytes=5-", answer(server, "206 Partial Content", 5, "56"));
            assertEquals("bytes=7-", answer(server, "206 Partial Content", 3, "7"));
            assertEquals("bytes=8-", answer(server, "206 Partial Content", 2, "89"));

            future.get(10, TimeUnit.SECONDS);
        }
    }

    private static void assertResumesAfterEveryInterruption(DefaultAsyncHttpClientConfig.Builder config) throws Exception {
        MemoryListener listener = new MemoryListener();
        try (ServerSocket server = loopbackServer();
             AsyncHttpClient client = asyncHttpClient(config.addIOExceptionFilter(new ResumableIOExceptionFilter()))) {
            ListenableFuture<Response> future = client.prepareGet(url(server))
                    .execute(new ResumableAsyncHandler().setResumableListener(listener));

            assertNull(answer(server, "200 OK", 10, "0123"));
            assertEquals("bytes=4-", answer(server, "206 Partial Content", 6, "45"));
            assertEquals("bytes=6-", answer(server, "206 Partial Content", 4, "6789"));

            future.get(10, TimeUnit.SECONDS);
        }
        assertEquals("0123456789", listener.received.toString("ISO-8859-1"));
    }

    private static ServerSocket loopbackServer() throws IOException {
        ServerSocket server = new ServerSocket(0, 5, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}));
        server.setSoTimeout(10_000);
        return server;
    }

    private static String url(ServerSocket server) {
        return "http://127.0.0.1:" + server.getLocalPort() + "/file";
    }

    /** Answers one request with {@code body}, closes the connection and returns the request's Range header. */
    private static String answer(ServerSocket server, String status, int contentLength, String body) throws IOException {
        try (Socket socket = server.accept()) {
            socket.setSoTimeout(10_000);
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), ISO_8859_1));
            String range = null;
            String line;
            while ((line = in.readLine()) != null && !line.isEmpty()) {
                if (line.toLowerCase(Locale.ROOT).startsWith("range:")) {
                    range = line.substring("range:".length()).trim();
                }
            }
            socket.getOutputStream().write(("HTTP/1.1 " + status + "\r\nContent-Length: " + contentLength
                    + "\r\nConnection: close\r\n\r\n" + body).getBytes(ISO_8859_1));
            return range;
        }
    }

    private static class MemoryListener implements ResumableListener {

        private final ByteArrayOutputStream received = new ByteArrayOutputStream();

        @Override
        public void onBytesReceived(ByteBuffer byteBuffer) {
            byte[] bytes = new byte[byteBuffer.remaining()];
            byteBuffer.duplicate().get(bytes);
            received.write(bytes, 0, bytes.length);
        }

        @Override
        public void onAllBytesReceived() {
        }

        @Override
        public long length() {
            return received.size();
        }
    }
}
