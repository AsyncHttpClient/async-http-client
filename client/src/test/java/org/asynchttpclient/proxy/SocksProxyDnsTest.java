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
package org.asynchttpclient.proxy;

import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.resolver.InetNameResolver;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.ImmediateEventExecutor;
import io.netty.util.concurrent.Promise;
import org.asynchttpclient.AsyncCompletionHandler;
import org.asynchttpclient.AsyncHttpClient;
import org.asynchttpclient.DefaultAsyncHttpClientConfig;
import org.asynchttpclient.RequestBuilder;
import org.asynchttpclient.Response;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static java.util.Collections.singletonList;
import static org.asynchttpclient.Dsl.asyncHttpClient;
import static org.asynchttpclient.Dsl.config;
import static org.asynchttpclient.Dsl.get;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SocksProxyDnsTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void socks5UsesCustomDestinationResolverByDefault(boolean useResolverGroup) throws Exception {
        RecordingResolver resolver = new RecordingResolver(true);
        try (StubProxy proxy = new StubProxy(ProxyType.SOCKS_V5);
             AddressResolverGroup<InetSocketAddress> group = resolverGroup(resolver)) {
            DefaultAsyncHttpClientConfig.Builder builder = clientConfig();
            if (useResolverGroup) {
                builder.setAddressResolverGroup(group);
            }
            try (AsyncHttpClient client = asyncHttpClient(builder)) {
                Response response = client.executeRequest(get("http://origin.invalid:43210/path")
                        .setNameResolver(resolver)
                        .setProxyServer(new ProxyServer.Builder("proxy.test", proxy.port()).setProxyType(ProxyType.SOCKS_V5)))
                        .get(10, TimeUnit.SECONDS);
                assertEquals("127.0.0.1:43210", response.getResponseBody());
                assertEquals(List.of("origin.invalid", "proxy.test"), resolver.hosts);
                proxy.assertServed();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"SOCKS_V4,false,false,false,false",
            "SOCKS_V5,false,false,false,false",
            "SOCKS_V4,true,false,false,false",
            "SOCKS_V5,true,false,false,false",
            "SOCKS_V4,false,true,false,false",
            "SOCKS_V5,false,true,false,false",
            "SOCKS_V4,true,true,false,false",
            "SOCKS_V5,true,true,false,false",
            "SOCKS_V5,false,false,true,false",
            "SOCKS_V5,true,false,true,false",
            "SOCKS_V4,false,false,false,true",
            "SOCKS_V5,false,false,false,true",
            "SOCKS_V4,true,false,false,true",
            "SOCKS_V5,true,false,false,true",
            "SOCKS_V4,false,true,false,true",
            "SOCKS_V5,false,true,false,true",
            "SOCKS_V4,true,true,false,true",
            "SOCKS_V5,true,true,false,true",
            "SOCKS_V5,false,false,true,true",
            "SOCKS_V5,true,false,true,true"})
    void destinationResolutionDependsOnProxyTypeAndOption(ProxyType type, boolean useResolverGroup, boolean explicitAddress,
                                                         boolean globalProxy, boolean remoteDnsEnabled) throws Exception {
        boolean remoteDns = remoteDnsEnabled && type == ProxyType.SOCKS_V5;
        RecordingResolver resolver = new RecordingResolver(!remoteDns);
        List<InetSocketAddress> connectAttempts = new CopyOnWriteArrayList<>();
        try (StubProxy proxy = new StubProxy(type);
             AddressResolverGroup<InetSocketAddress> group = resolverGroup(resolver)) {
            DefaultAsyncHttpClientConfig.Builder builder = clientConfig().setSocks5RemoteDnsEnabled(remoteDnsEnabled);
            ProxyServer.Builder proxyBuilder = new ProxyServer.Builder("proxy.test", proxy.port()).setProxyType(type);
            if (globalProxy) {
                builder.setProxyServer(proxyBuilder);
            }
            if (useResolverGroup) {
                builder.setAddressResolverGroup(group);
            }
            try (AsyncHttpClient client = asyncHttpClient(builder)) {
                RequestBuilder request = get("http://origin.invalid:43210/path").setNameResolver(resolver);
                if (!globalProxy) {
                    request.setProxyServer(proxyBuilder);
                }
                if (explicitAddress) {
                    request.setAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 2}));
                }
                Response response = client.executeRequest(request, recordingHandler(connectAttempts)).get(10, TimeUnit.SECONDS);
                assertEquals(200, response.getStatusCode());
                String expectedHost = explicitAddress ? "127.0.0.2" : remoteDns ? "origin.invalid" : "127.0.0.1";
                assertEquals(expectedHost + ":43210", response.getResponseBody());
                assertEquals(!remoteDns && !explicitAddress
                        ? List.of("origin.invalid", "proxy.test") : singletonList("proxy.test"), resolver.hosts);
                assertEquals(1, connectAttempts.size());
                assertEquals(remoteDns && !explicitAddress, connectAttempts.get(0).isUnresolved());
                proxy.assertServed();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void socks5RemoteDnsSurvivesCrossOriginRedirect(boolean useResolverGroup, boolean explicitAddress) throws Exception {
        RecordingResolver resolver = new RecordingResolver(false);
        List<InetSocketAddress> connectAttempts = new CopyOnWriteArrayList<>();
        try (StubProxy proxy = new StubProxy(ProxyType.SOCKS_V5, "http://redirected.invalid:43211/redirected");
             AddressResolverGroup<InetSocketAddress> group = resolverGroup(resolver)) {
            DefaultAsyncHttpClientConfig.Builder builder = clientConfig().setSocks5RemoteDnsEnabled(true)
                    .setFollowRedirect(true)
                    .setProxyServer(new ProxyServer.Builder("proxy.test", proxy.port()).setProxyType(ProxyType.SOCKS_V5));
            if (useResolverGroup) {
                builder.setAddressResolverGroup(group);
            }
            try (AsyncHttpClient client = asyncHttpClient(builder)) {
                RequestBuilder request = get("http://origin.invalid:43210/path").setNameResolver(resolver);
                if (explicitAddress) {
                    request.setAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 2}));
                }
                Response response = client.executeRequest(request, recordingHandler(connectAttempts)).get(10, TimeUnit.SECONDS);
                assertEquals(200, response.getStatusCode());
                assertEquals("redirected.invalid:43211", response.getResponseBody());
                assertEquals(List.of(explicitAddress ? "127.0.0.2:43210" : "origin.invalid:43210",
                        "redirected.invalid:43211"), proxy.destinations);
                assertEquals(List.of("proxy.test", "proxy.test"), resolver.hosts);
                assertEquals(2, connectAttempts.size());
                assertEquals(!explicitAddress, connectAttempts.get(0).isUnresolved());
                assertTrue(connectAttempts.get(1).isUnresolved());
                assertEquals("redirected.invalid", connectAttempts.get(1).getHostString());
                proxy.assertServed();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"127.0.0.2, 127.0.0.2", "[::1], 0:0:0:0:0:0:0:1"})
    void socks5KeepsIpLiteralDestinations(String host, String expectedHost) throws Exception {
        try (StubProxy proxy = new StubProxy(ProxyType.SOCKS_V5);
             AsyncHttpClient client = asyncHttpClient(clientConfig().setSocks5RemoteDnsEnabled(true))) {
            Response response = client.prepareGet("http://" + host + ":43210/path")
                    .setProxyServer(new ProxyServer.Builder("127.0.0.1", proxy.port()).setProxyType(ProxyType.SOCKS_V5))
                    .execute().get(10, TimeUnit.SECONDS);
            assertEquals(200, response.getStatusCode());
            assertEquals(expectedHost + ":43210", response.getResponseBody());
            proxy.assertServed();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"direct", "bypass", "http"})
    void otherRoutesKeepLocalResolution(String route) throws Exception {
        RecordingResolver resolver = new RecordingResolver(true);
        try (StubProxy server = new StubProxy(null);
             AsyncHttpClient client = asyncHttpClient(clientConfig().setSocks5RemoteDnsEnabled(true))) {
            RequestBuilder request = get("http://origin.invalid:" + server.port() + "/path").setNameResolver(resolver);
            if (!"direct".equals(route)) {
                ProxyServer.Builder proxy = new ProxyServer.Builder("proxy.test", server.port());
                if ("bypass".equals(route)) {
                    proxy.setProxyType(ProxyType.SOCKS_V5).setNonProxyHosts(singletonList("origin.invalid"));
                }
                request.setProxyServer(proxy);
            }
            Response response = client.executeRequest(request).get(10, TimeUnit.SECONDS);
            assertEquals(200, response.getStatusCode());
            assertEquals(singletonList("http".equals(route) ? "proxy.test" : "origin.invalid"), resolver.hosts);
            server.assertServed();
        }
    }

    private static AsyncCompletionHandler<Response> recordingHandler(List<InetSocketAddress> connectAttempts) {
        return new AsyncCompletionHandler<Response>() {
            @Override
            public void onTcpConnectAttempt(InetSocketAddress remoteAddress) {
                connectAttempts.add(remoteAddress);
            }

            @Override
            public Response onCompleted(Response response) {
                return response;
            }
        };
    }

    private static DefaultAsyncHttpClientConfig.Builder clientConfig() {
        return config().setIoThreadsCount(1).setMaxRequestRetry(0).setRequestTimeout(Duration.ofSeconds(5));
    }

    private static AddressResolverGroup<InetSocketAddress> resolverGroup(RecordingResolver resolver) {
        return new AddressResolverGroup<InetSocketAddress>() {
            @Override
            protected AddressResolver<InetSocketAddress> newResolver(EventExecutor executor) {
                return resolver.asAddressResolver();
            }
        };
    }

    private static final class RecordingResolver extends InetNameResolver {
        final List<String> hosts = new CopyOnWriteArrayList<>();
        private final boolean resolveOrigin;

        RecordingResolver(boolean resolveOrigin) {
            super(ImmediateEventExecutor.INSTANCE);
            this.resolveOrigin = resolveOrigin;
        }

        @Override
        protected void doResolve(String host, Promise<InetAddress> promise) throws Exception {
            hosts.add(host);
            if ("proxy.test".equals(host) || resolveOrigin && "origin.invalid".equals(host)) {
                promise.setSuccess(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}));
            } else {
                promise.setFailure(new UnknownHostException(host));
            }
        }

        @Override
        protected void doResolveAll(String host, Promise<List<InetAddress>> promise) throws Exception {
            Promise<InetAddress> address = ImmediateEventExecutor.INSTANCE.newPromise();
            doResolve(host, address);
            if (address.isSuccess()) {
                promise.setSuccess(singletonList(address.getNow()));
            } else {
                promise.setFailure(address.cause());
            }
        }
    }

    private static final class StubProxy implements AutoCloseable {
        private final ServerSocket server = new ServerSocket(0, 1, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}));
        private final ExecutorService executor = Executors.newSingleThreadExecutor();
        private final Future<?> serving;
        final List<String> destinations = new CopyOnWriteArrayList<>();

        StubProxy(ProxyType type) throws IOException {
            this(type, null);
        }

        StubProxy(ProxyType type, String redirectUrl) throws IOException {
            serving = executor.submit(() -> {
                for (int i = 0; i < (redirectUrl == null ? 1 : 2); i++) {
                    try (Socket socket = server.accept()) {
                        socket.setSoTimeout(5000);
                        DataInputStream in = new DataInputStream(socket.getInputStream());
                        OutputStream out = socket.getOutputStream();
                        String destination = "direct";
                        if (type == ProxyType.SOCKS_V5) {
                            assertEquals(5, in.readUnsignedByte());
                            in.readFully(new byte[in.readUnsignedByte()]);
                            out.write(new byte[]{5, 0});
                            assertEquals(5, in.readUnsignedByte());
                            assertEquals(1, in.readUnsignedByte());
                            assertEquals(0, in.readUnsignedByte());
                            int addressType = in.readUnsignedByte();
                            if (addressType == 3) {
                                byte[] host = new byte[in.readUnsignedByte()];
                                in.readFully(host);
                                destination = new String(host, StandardCharsets.US_ASCII);
                            } else {
                                assertTrue(addressType == 1 || addressType == 4);
                                byte[] address = new byte[addressType == 1 ? 4 : 16];
                                in.readFully(address);
                                destination = InetAddress.getByAddress(address).getHostAddress();
                            }
                            destination += ":" + in.readUnsignedShort();
                            out.write(new byte[]{5, 0, 0, 1, 127, 0, 0, 1, 0, 0});
                        } else if (type == ProxyType.SOCKS_V4) {
                            assertEquals(4, in.readUnsignedByte());
                            assertEquals(1, in.readUnsignedByte());
                            int port = in.readUnsignedShort();
                            byte[] address = new byte[4];
                            in.readFully(address);
                            readZeroTerminated(in);
                            destination = address[0] == 0 && address[1] == 0 && address[2] == 0 && address[3] != 0
                                    ? readZeroTerminated(in) : InetAddress.getByAddress(address).getHostAddress();
                            destination += ":" + port;
                            out.write(new byte[]{0, 90, 0, 0, 127, 0, 0, 1});
                        }
                        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.US_ASCII));
                        assertTrue(reader.readLine().startsWith("GET "));
                        while (!reader.readLine().isEmpty()) {
                            // Read the HTTP headers before replying through the tunnel.
                        }
                        destinations.add(destination);
                        String response = i == 0 && redirectUrl != null
                                ? "HTTP/1.1 302 Found\r\nConnection: close\r\nLocation: " + redirectUrl + "\r\nContent-Length: 0\r\n\r\n"
                                : "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: " + destination.length()
                                        + "\r\n\r\n" + destination;
                        out.write(response.getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                }
            });
        }

        private static String readZeroTerminated(DataInputStream in) throws IOException {
            StringBuilder value = new StringBuilder();
            int b;
            while ((b = in.readUnsignedByte()) != 0) {
                value.append((char) b);
            }
            return value.toString();
        }

        int port() {
            return server.getLocalPort();
        }

        void assertServed() throws Exception {
            serving.get(10, TimeUnit.SECONDS);
        }

        @Override
        public void close() throws IOException {
            server.close();
            executor.shutdownNow();
        }
    }
}
