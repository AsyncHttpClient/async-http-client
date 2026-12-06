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
package org.asynchttpclient.ws;

import io.netty.handler.codec.TooLongFrameException;
import org.asynchttpclient.AsyncHttpClient;
import org.asynchttpclient.ListenableFuture;
import org.asynchttpclient.Response;
import org.asynchttpclient.exception.TooManyConnectionsException;
import org.eclipse.jetty.server.handler.AbstractHandler;
import org.eclipse.jetty.servlet.ServletContextHandler;
import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.api.WebSocketAdapter;
import org.eclipse.jetty.websocket.server.config.JettyWebSocketServletContainerInitializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.asynchttpclient.Dsl.asyncHttpClient;
import static org.asynchttpclient.Dsl.config;
import static org.asynchttpclient.ws.WebSocketUtils.getAcceptKey;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class WebSocketMessageTooBigTest extends AbstractBasicWebSocketTest {

    private static volatile CompletableFuture<Integer> serverCloseCode = new CompletableFuture<>();

    public static class FragmentedSender extends WebSocketAdapter {

        @Override
        public void onWebSocketConnect(Session session) {
            super.onWebSocketConnect(session);
            try {
                String fragment = "x".repeat(1000);
                for (int i = 0; i < 4; i++) {
                    getRemote().sendPartialString(fragment, i == 3);
                }
            } catch (IOException e) {
                serverCloseCode.completeExceptionally(e);
            }
        }

        @Override
        public void onWebSocketClose(int statusCode, String reason) {
            serverCloseCode.complete(statusCode);
            super.onWebSocketClose(statusCode, reason);
        }
    }

    @Override
    public AbstractHandler configureHandler() {
        ServletContextHandler context = new ServletContextHandler(ServletContextHandler.SESSIONS);
        context.setContextPath("/");
        JettyWebSocketServletContainerInitializer.configure(context,
                (servletContext, wsContainer) -> wsContainer.addMapping("/", FragmentedSender.class));
        return context;
    }

    @Test
    @Timeout(unit = TimeUnit.MILLISECONDS, value = 30000)
    public void aMessageOverTheBufferLimitClosesWith1009() throws Exception {
        serverCloseCode = new CompletableFuture<>();
        try (AsyncHttpClient client = asyncHttpClient(config().setWebSocketMaxBufferSize(1024))) {
            client.prepareGet(getTargetUrl()).execute(new WebSocketUpgradeHandler.Builder().build()).get();
            assertEquals(1009, serverCloseCode.get(10, TimeUnit.SECONDS));
        }
    }

    /**
     * Frames the decoder already holds behind the message are not delivered after onError, the WebSocket refuses
     * sends once the 1009 is out, the connection keeps its permit until it is closed, and a frame the decoder refuses
     * while the client waits for the server to close gets no second close frame and ends the WebSocket once.
     */
    @Test
    @Timeout(unit = TimeUnit.MILLISECONDS, value = 30000)
    public void aMessageOverTheBufferLimitEndsTheWebSocketOnce() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<Integer> clientCloseCode = CompletableFuture.supplyAsync(() -> {
                try (Socket socket = server.accept()) {
                    upgrade(socket, new byte[0]);
                    // The client's first frame says its listener has the WebSocket.
                    readFrame(socket.getInputStream());
                    ByteArrayOutputStream frames = new ByteArrayOutputStream();
                    frames.write(tooBigMessage());
                    frames.write(frame(0x81, "after".getBytes(US_ASCII)));
                    // A reserved opcode, which the decoder refuses with an exception of its own.
                    frames.write(frame(0x83, new byte[0]));
                    socket.getOutputStream().write(frames.toByteArray());
                    int code = readCloseCode(socket.getInputStream());
                    assertClientWaits(socket);
                    return code;
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            });

            List<String> texts = new CopyOnWriteArrayList<>();
            AtomicInteger errors = new AtomicInteger();
            AtomicInteger closes = new AtomicInteger();
            AtomicBoolean openAfterError = new AtomicBoolean(true);
            CompletableFuture<Boolean> sendAfterErrorFailed = new CompletableFuture<>();
            CompletableFuture<ListenableFuture<Response>> refused = new CompletableFuture<>();
            CompletableFuture<ListenableFuture<Response>> next = new CompletableFuture<>();
            CompletableFuture<Integer> closed = new CompletableFuture<>();
            try (AsyncHttpClient client = asyncHttpClient(config().setWebSocketMaxBufferSize(64).setMaxConnections(1))) {
                client.prepareGet("ws://127.0.0.1:" + server.getLocalPort() + '/').execute(new WebSocketUpgradeHandler.Builder()
                        .addWebSocketListener(new WebSocketListener() {
                            private volatile WebSocket webSocket;

                            @Override
                            public void onOpen(WebSocket websocket) {
                                webSocket = websocket;
                                websocket.sendTextFrame("ready");
                            }

                            @Override
                            public void onTextFrame(String payload, boolean finalFragment, int rsv) {
                                texts.add(payload);
                            }

                            @Override
                            public void onError(Throwable t) {
                                errors.incrementAndGet();
                                openAfterError.set(webSocket.isOpen());
                                webSocket.sendTextFrame("late").addListener(f -> sendAfterErrorFailed.complete(!f.isSuccess()));
                                refused.complete(client.prepareGet("http://localhost:" + port1 + '/').execute());
                            }

                            @Override
                            public void onClose(WebSocket websocket, int code, String reason) {
                                closes.incrementAndGet();
                                next.complete(client.prepareGet("http://localhost:" + port1 + '/').execute());
                                closed.complete(code);
                            }
                        }).build()).get(10, TimeUnit.SECONDS);

                assertEquals(1009, clientCloseCode.get(10, TimeUnit.SECONDS));
                assertEquals(1006, closed.get(10, TimeUnit.SECONDS));
                ExecutionException thrown = assertThrows(ExecutionException.class,
                        () -> refused.get(10, TimeUnit.SECONDS).get(10, TimeUnit.SECONDS));
                assertInstanceOf(TooManyConnectionsException.class, thrown.getCause());
                next.get(10, TimeUnit.SECONDS).get(10, TimeUnit.SECONDS);
                assertTrue(sendAfterErrorFailed.get(10, TimeUnit.SECONDS), "a frame was sent after the close frame");
            }
            assertEquals(1, errors.get());
            assertEquals(1, closes.get());
            assertFalse(openAfterError.get(), "still open after the close frame");
            assertTrue(texts.isEmpty(), "delivered after onError: " + texts);
        }
    }

    /**
     * A message too big that comes along with the upgrade response fails the upgrade, before the WebSocket opens, and
     * the frames before it are dropped.
     */
    @Test
    @Timeout(unit = TimeUnit.MILLISECONDS, value = 30000)
    public void aMessageOverTheBufferLimitWithTheUpgradeResponseFailsTheUpgrade() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<Integer> clientCloseCode = CompletableFuture.supplyAsync(() -> {
                try (Socket socket = server.accept()) {
                    ByteArrayOutputStream frames = new ByteArrayOutputStream();
                    frames.write(frame(0x81, "early".getBytes(US_ASCII)));
                    frames.write(tooBigMessage());
                    upgrade(socket, frames.toByteArray());
                    int code = readCloseCode(socket.getInputStream());
                    // Returns once the client has closed the connection in turn.
                    socket.shutdownOutput();
                    while (socket.getInputStream().read() >= 0) {
                        // Nothing else is expected.
                    }
                    return code;
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            });

            AtomicBoolean opened = new AtomicBoolean();
            AtomicInteger errors = new AtomicInteger();
            AtomicInteger closes = new AtomicInteger();
            List<String> texts = new CopyOnWriteArrayList<>();
            try (AsyncHttpClient client = asyncHttpClient(config().setWebSocketMaxBufferSize(64).setIoThreadsCount(1))) {
                ExecutionException thrown = assertThrows(ExecutionException.class, () -> client
                        .prepareGet("ws://127.0.0.1:" + server.getLocalPort() + '/')
                        .execute(new WebSocketUpgradeHandler.Builder().addWebSocketListener(new WebSocketListener() {
                            @Override
                            public void onOpen(WebSocket websocket) {
                                opened.set(true);
                            }

                            @Override
                            public void onTextFrame(String payload, boolean finalFragment, int rsv) {
                                texts.add(payload);
                            }

                            @Override
                            public void onClose(WebSocket websocket, int code, String reason) {
                                closes.incrementAndGet();
                            }

                            @Override
                            public void onError(Throwable t) {
                                errors.incrementAndGet();
                            }
                        }).build()).get(10, TimeUnit.SECONDS));

                assertInstanceOf(TooLongFrameException.class, thrown.getCause());
                assertEquals(1009, clientCloseCode.get(10, TimeUnit.SECONDS));
                // The only event loop runs this request after it has handled the closed connection.
                client.prepareGet("http://127.0.0.1:" + port1 + '/').execute().get(10, TimeUnit.SECONDS);
            }
            assertFalse(opened.get(), "opened after the upgrade failed");
            assertEquals(1, errors.get());
            assertEquals(0, closes.get());
            assertTrue(texts.isEmpty(), "delivered after the upgrade failed: " + texts);
        }
    }

    @Test
    @Timeout(unit = TimeUnit.MILLISECONDS, value = 30000)
    public void theServerCloseFrameEndsTheWaitWithItsCode() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<Integer> clientCloseCode = CompletableFuture.supplyAsync(() -> {
                try (Socket socket = server.accept()) {
                    upgrade(socket, new byte[0]);
                    readFrame(socket.getInputStream());
                    socket.getOutputStream().write(tooBigMessage());
                    int code = readCloseCode(socket.getInputStream());
                    // Echoes the 1009 and leaves closing the connection to the client.
                    socket.getOutputStream().write(frame(0x88, new byte[]{0x03, (byte) 0xF1}));
                    while (socket.getInputStream().read() >= 0) {
                        // Nothing else is expected.
                    }
                    return code;
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            });

            CompletableFuture<Integer> closed = new CompletableFuture<>();
            try (AsyncHttpClient client = asyncHttpClient(config().setWebSocketMaxBufferSize(64))) {
                client.prepareGet("ws://127.0.0.1:" + server.getLocalPort() + '/').execute(new WebSocketUpgradeHandler.Builder()
                        .addWebSocketListener(new WebSocketListener() {
                            @Override
                            public void onOpen(WebSocket websocket) {
                                websocket.sendTextFrame("ready");
                            }

                            @Override
                            public void onClose(WebSocket websocket, int code, String reason) {
                                closed.complete(code);
                            }

                            @Override
                            public void onError(Throwable t) {
                            }
                        }).build()).get(10, TimeUnit.SECONDS);

                assertEquals(1009, closed.get(10, TimeUnit.SECONDS));
                assertEquals(1009, clientCloseCode.get(10, TimeUnit.SECONDS));
            }
        }
    }

    /** Answers the upgrade request on {@code socket} and writes {@code frames} in the same write. */
    private static void upgrade(Socket socket, byte[] frames) throws IOException {
        InputStream in = socket.getInputStream();
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        while (!head.toString(US_ASCII).endsWith("\r\n\r\n")) {
            int b = in.read();
            if (b < 0) {
                throw new IOException("Upgrade request ended early");
            }
            head.write(b);
        }
        String key = null;
        for (String line : head.toString(US_ASCII).split("\r\n")) {
            if (line.toLowerCase(Locale.ROOT).startsWith("sec-websocket-key:")) {
                key = line.substring(line.indexOf(':') + 1).trim();
            }
        }
        if (key == null) {
            throw new IOException("No Sec-WebSocket-Key in " + head);
        }
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        response.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + getAcceptKey(key) + "\r\n\r\n").getBytes(US_ASCII));
        response.write(frames);
        OutputStream out = socket.getOutputStream();
        out.write(response.toByteArray());
        out.flush();
    }

    /** Two text fragments of 40 bytes each: over a 64-byte buffer once aggregated. */
    private static byte[] tooBigMessage() throws IOException {
        byte[] fragment = "x".repeat(40).getBytes(US_ASCII);
        ByteArrayOutputStream message = new ByteArrayOutputStream();
        message.write(frame(0x01, fragment));
        message.write(frame(0x80, fragment));
        return message.toByteArray();
    }

    private static byte[] frame(int finAndOpcode, byte[] payload) {
        byte[] frame = new byte[2 + payload.length];
        frame[0] = (byte) finAndOpcode;
        frame[1] = (byte) payload.length;
        System.arraycopy(payload, 0, frame, 2, payload.length);
        return frame;
    }

    /** Reads client frames until a close frame, and returns its status code. */
    private static int readCloseCode(InputStream in) throws IOException {
        while (true) {
            int first = in.read();
            if (first < 0) {
                throw new IOException("Connection closed before a close frame");
            }
            int opcode = first & 0x0F;
            byte[] payload = readPayload(in);
            if (opcode == 0x8) {
                return ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF);
            }
        }
    }

    /** Fails if the client sends anything else or closes the connection within half a second. */
    private static void assertClientWaits(Socket socket) throws IOException {
        socket.setSoTimeout(500);
        assertThrows(SocketTimeoutException.class, () -> socket.getInputStream().read());
    }

    private static void readFrame(InputStream in) throws IOException {
        if (in.read() < 0) {
            throw new IOException("Connection closed");
        }
        readPayload(in);
    }

    /** Reads the rest of a masked client frame with a payload under 126 bytes, unmasked. */
    private static byte[] readPayload(InputStream in) throws IOException {
        int length = in.read() & 0x7F;
        byte[] mask = in.readNBytes(4);
        byte[] payload = in.readNBytes(length);
        for (int i = 0; i < payload.length; i++) {
            payload[i] ^= mask[i % 4];
        }
        return payload;
    }
}
