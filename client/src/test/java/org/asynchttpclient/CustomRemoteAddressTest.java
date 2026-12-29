/*
 *    Copyright (c) 2016-2023 AsyncHttpClient Project. All rights reserved.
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

import io.netty.util.internal.SocketUtils;
import org.asynchttpclient.test.TestUtils.AsyncCompletionHandlerAdapter;
import org.asynchttpclient.testserver.HttpServer;
import org.asynchttpclient.testserver.HttpTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.asynchttpclient.Dsl.get;
import static org.asynchttpclient.test.TestUtils.TIMEOUT;
import static org.junit.jupiter.api.Assertions.assertEquals;

public class CustomRemoteAddressTest extends HttpTest {

    private HttpServer server;

    @BeforeEach
    public void start() throws Throwable {
        server = new HttpServer();
        server.start();
    }

    @AfterEach
    public void stop() throws Throwable {
        server.close();
    }

    @Test
    public void getRootUrlWithCustomRemoteAddress() throws Throwable {
        withClient().run(client ->
                withServer(server).run(server -> {
                    String url = server.getHttpUrl();
                    server.enqueueOk();
                    RequestBuilder request = get(url).setAddress(SocketUtils.addressByName("localhost"));
                    Response response = client.executeRequest(request, new AsyncCompletionHandlerAdapter()).get(TIMEOUT, SECONDS);
                    assertEquals(response.getStatusCode(), 200);
                }));
    }

    /**
     * A pooled connection must not be handed to a request that pinned a different explicit
     * address: the partition key used to describe only the host, so the second request below
     * was served by the first address's server even though it pinned the second.
     */
    @Test
    public void explicitAddressIsNotIgnoredOnPoolReuse() throws Throwable {
        // macOS configures only 127.0.0.1 on the loopback interface by default, so binding
        // 127.0.0.2 fails there with BindException; skip where the second loopback address
        // is not available (Linux and Windows treat the whole 127/8 block as loopback).
        try (ServerSocket first = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
             ServerSocket second = bindSecondLoopback(first.getLocalPort())) {
            serveBody(first, "first");
            serveBody(second, "second");
            String url = "http://localhost:" + first.getLocalPort() + "/";
            withClient().run(client -> {
                Response r1 = client.executeRequest(get(url).setAddress(InetAddress.getByName("127.0.0.1"))).get(TIMEOUT, SECONDS);
                assertEquals("first", r1.getResponseBody());
                Response r2 = client.executeRequest(get(url).setAddress(InetAddress.getByName("127.0.0.2"))).get(TIMEOUT, SECONDS);
                assertEquals("second", r2.getResponseBody());
                // The same pinned address still reuses its own pooled connection.
                Response r3 = client.executeRequest(get(url).setAddress(InetAddress.getByName("127.0.0.1"))).get(TIMEOUT, SECONDS);
                assertEquals("first", r3.getResponseBody());
            });
        }
    }

    private static ServerSocket bindSecondLoopback(int port) throws IOException {
        try {
            return new ServerSocket(port, 50, InetAddress.getByName("127.0.0.2"));
        } catch (BindException e) {
            Assumptions.abort("127.0.0.2 is not a local address on this platform: " + e.getMessage());
            throw e; // unreachable, abort() always throws
        }
    }

    private static void serveBody(ServerSocket serverSocket, String body) {
        Thread thread = new Thread(() -> {
            while (!serverSocket.isClosed()) {
                try (Socket socket = serverSocket.accept()) {
                    BufferedReader reader = new BufferedReader(
                            new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                    OutputStream out = socket.getOutputStream();
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.isEmpty()) {
                            byte[] bytes = body.getBytes(StandardCharsets.US_ASCII);
                            out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + bytes.length + "\r\n\r\n")
                                    .getBytes(StandardCharsets.US_ASCII));
                            out.write(bytes);
                            out.flush();
                        }
                    }
                } catch (IOException e) {
                    if (!serverSocket.isClosed()) {
                        throw new UncheckedIOException(e);
                    }
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
    }
}
