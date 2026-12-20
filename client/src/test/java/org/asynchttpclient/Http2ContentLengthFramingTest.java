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

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http2.DefaultHttp2DataFrame;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.pkitesting.CertificateBuilder;
import io.netty.pkitesting.X509Bundle;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.GlobalEventExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.asynchttpclient.Dsl.asyncHttpClient;
import static org.asynchttpclient.Dsl.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RFC 9113 section 8.1.1: a response whose content length does not equal the sum of its DATA frame payload
 * lengths is malformed and has to be failed as a stream error. Netty's decoder keeps the running total, but
 * abandons the comparison when a client response ends having received nothing at all, so a response that
 * declares content and sends none is delivered as a successful empty one however it ends: on its own HEADERS
 * frame, on an empty DATA frame, or on trailers. The same response over HTTP/1.1 cannot be passed off as
 * complete, since the body is framed by the header and the missing bytes end as a closed channel.
 */
public class Http2ContentLengthFramingTest {

    private NioEventLoopGroup serverGroup;
    private Channel serverChannel;
    private ChannelGroup serverChildChannels;
    private SslContext serverSslCtx;
    private int serverPort;

    @BeforeEach
    public void startServer() throws Exception {
        X509Bundle bundle = new CertificateBuilder().subject("CN=localhost").setIsCertificateAuthority(true).buildSelfSigned();
        serverSslCtx = SslContextBuilder.forServer(bundle.toKeyManagerFactory())
                .applicationProtocolConfig(new ApplicationProtocolConfig(
                        ApplicationProtocolConfig.Protocol.ALPN,
                        ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
                        ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT,
                        ApplicationProtocolNames.HTTP_2, ApplicationProtocolNames.HTTP_1_1))
                .build();
        serverGroup = new NioEventLoopGroup(1);
        serverChildChannels = new DefaultChannelGroup("h2-content-length", GlobalEventExecutor.INSTANCE);

        ServerBootstrap bootstrap = new ServerBootstrap()
                .group(serverGroup)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        serverChildChannels.add(ch);
                        ch.pipeline()
                                .addLast("ssl", serverSslCtx.newHandler(ch.alloc()))
                                .addLast(Http2FrameCodecBuilder.forServer().build())
                                .addLast(new Http2MultiplexHandler(new ChannelInitializer<Http2StreamChannel>() {
                                    @Override
                                    protected void initChannel(Http2StreamChannel streamCh) {
                                        streamCh.pipeline().addLast(new ContentLengthHandler());
                                    }
                                }));
                    }
                });
        serverChannel = bootstrap.bind(0).sync().channel();
        serverPort = ((InetSocketAddress) serverChannel.localAddress()).getPort();
    }

    @AfterEach
    public void stopServer() throws InterruptedException {
        if (serverChildChannels != null) {
            serverChildChannels.close().sync();
        }
        if (serverChannel != null) {
            serverChannel.close().sync();
        }
        if (serverGroup != null) {
            serverGroup.shutdownGracefully(0, 100, TimeUnit.MILLISECONDS).sync();
        }
        ReferenceCountUtil.release(serverSslCtx);
    }

    private String url(String path) {
        return "https://localhost:" + serverPort + path;
    }

    private AsyncHttpClient client() {
        return asyncHttpClient(config()
                .setUseInsecureTrustManager(true)
                .setHttp2Enabled(true)
                .setMaxConnectionsPerHost(1)
                .setRequestTimeout(Duration.ofSeconds(15)));
    }

    /**
     * Answers each :path with a response that ends on its HEADERS frame, declaring a content length that
     * either describes what it carries or promises content it never sends.
     */
    private static class ContentLengthHandler extends SimpleChannelInboundHandler<Object> {

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, Object msg) throws IOException {
            if (!(msg instanceof Http2HeadersFrame) || !((Http2HeadersFrame) msg).isEndStream()) {
                return;
            }
            CharSequence path = ((Http2HeadersFrame) msg).headers().path();
            String requested = path == null ? "" : path.toString();

            if (requested.equals("/nothing")) {
                endOnHeaders(ctx, status(200, 5));
            } else if (requested.equals("/gzipped-nothing")) {
                endOnHeaders(ctx, status(200, 5).set("content-encoding", "gzip"));
            } else if (requested.equals("/empty")) {
                endOnHeaders(ctx, status(200, 0));
            } else if (requested.equals("/not-modified")) {
                endOnHeaders(ctx, status(304, 7));
            } else if (requested.equals("/no-content")) {
                endOnHeaders(ctx, status(204, 7));
            } else if (requested.equals("/head")) {
                endOnHeaders(ctx, status(200, 99));
            } else if (requested.equals("/head-encoded")) {
                endOnHeaders(ctx, status(200, 99).set("content-encoding", "gzip"));
            } else if (requested.equals("/empty-data")) {
                ctx.write(new DefaultHttp2HeadersFrame(status(200, 5), false));
                ctx.writeAndFlush(new DefaultHttp2DataFrame(Unpooled.EMPTY_BUFFER, true));
            } else if (requested.equals("/gzipped-empty-data")) {
                ctx.write(new DefaultHttp2HeadersFrame(status(200, 5).set("content-encoding", "gzip"), false));
                ctx.writeAndFlush(new DefaultHttp2DataFrame(Unpooled.EMPTY_BUFFER, true));
            } else if (requested.equals("/trailers-only")) {
                ctx.write(new DefaultHttp2HeadersFrame(status(200, 5), false));
                ctx.writeAndFlush(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers().set("x-trailer", "done"), true));
            } else if (requested.equals("/gzip-of-empty")) {
                byte[] compressed = gzip("");
                ctx.write(new DefaultHttp2HeadersFrame(status(200, compressed.length).set("content-encoding", "gzip"), false));
                ctx.writeAndFlush(new DefaultHttp2DataFrame(Unpooled.wrappedBuffer(compressed), true));
            } else if (requested.equals("/gzip")) {
                byte[] compressed = gzip("hello");
                ctx.write(new DefaultHttp2HeadersFrame(status(200, compressed.length).set("content-encoding", "gzip"), false));
                ctx.writeAndFlush(new DefaultHttp2DataFrame(Unpooled.wrappedBuffer(compressed), true));
            } else {
                ctx.write(new DefaultHttp2HeadersFrame(status(200, 3), false));
                ctx.writeAndFlush(new DefaultHttp2DataFrame(body("abc"), true));
            }
        }

        private static Http2Headers status(int code, long contentLength) {
            return new DefaultHttp2Headers().status(Integer.toString(code)).setLong("content-length", contentLength);
        }

        private static void endOnHeaders(ChannelHandlerContext ctx, Http2Headers headers) {
            ctx.writeAndFlush(new DefaultHttp2HeadersFrame(headers, true));
        }

        private static ByteBuf body(String content) {
            return Unpooled.copiedBuffer(content, US_ASCII);
        }

        private static byte[] gzip(String content) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
                gzip.write(content.getBytes(US_ASCII));
            }
            return out.toByteArray();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            ctx.close();
        }
    }

    private void assertFramingFailure(String path) throws Exception {
        try (AsyncHttpClient client = client()) {
            ExecutionException e = assertThrows(ExecutionException.class,
                    () -> client.prepareGet(url(path)).execute().get(10, SECONDS),
                    path + " promises content it never sends and has to fail the stream");
            IOException cause = assertInstanceOf(IOException.class, e.getCause());
            assertTrue(cause.getMessage().contains("Content-Length"),
                    "the failure has to name the Content-Length it contradicts, was: " + cause.getMessage());
        }
    }

    @Test
    public void responseEndingOnHeadersWithDeclaredContentFailsTheStream() throws Exception {
        assertFramingFailure("/nothing");
    }

    @Test
    public void compressedResponseEndingOnHeadersWithDeclaredContentFailsTheStream() throws Exception {
        assertFramingFailure("/gzipped-nothing");
    }

    @Test
    public void responseEndingOnAnEmptyDataFrameWithDeclaredContentFailsTheStream() throws Exception {
        assertFramingFailure("/empty-data");
    }

    @Test
    public void compressedResponseEndingOnAnEmptyDataFrameWithDeclaredContentFailsTheStream() throws Exception {
        assertFramingFailure("/gzipped-empty-data");
    }

    @Test
    public void responseEndingOnTrailersWithDeclaredContentFailsTheStream() throws Exception {
        assertFramingFailure("/trailers-only");
    }

    @Test
    public void responseEndingOnHeadersWithoutDeclaredContentIsDelivered() throws Exception {
        try (AsyncHttpClient client = client()) {
            Response response = client.prepareGet(url("/empty")).execute().get(10, SECONDS);
            assertEquals(200, response.getStatusCode());
            assertEquals("", response.getResponseBody());
        }
    }

    @Test
    public void contentLengthDescribingAnotherResponseIsNotAPromiseOfContent() throws Exception {
        try (AsyncHttpClient client = client()) {
            // RFC 9110 section 9.3.2: the Content-Length of a HEAD response is the length a GET would have
            // returned. Section 15.4.5: a 304 may repeat the header fields of the 200 it stands in for. A 204
            // must not carry the header at all, so one that does is left alone rather than failed over.
            Response head = client.prepareHead(url("/head")).execute().get(10, SECONDS);
            assertEquals(200, head.getStatusCode());
            assertEquals("99", head.getHeader("content-length"));

            Response notModified = client.prepareGet(url("/not-modified")).execute().get(10, SECONDS);
            assertEquals(304, notModified.getStatusCode());

            Response noContent = client.prepareGet(url("/no-content")).execute().get(10, SECONDS);
            assertEquals(204, noContent.getStatusCode());
        }
    }

    @Test
    public void compressedEmptyBodyIsDelivered() throws Exception {
        try (AsyncHttpClient client = client()) {
            // The declared length describes the gzip stream, which is not empty even though the body it
            // encodes is, so the content that satisfies it is counted before it is decompressed away.
            Response response = client.prepareGet(url("/gzip-of-empty")).execute().get(10, SECONDS);
            assertEquals(200, response.getStatusCode());
            assertEquals("", response.getResponseBody());
        }
    }

    @Test
    public void aDecompressedResponseExposesNeitherTheEncodingNorItsCompressedLength() throws Exception {
        try (AsyncHttpClient client = client()) {
            // Content-Length is kept for the framing check off the headers, not on them: the declared length
            // describes the compressed bytes, so handing it to the application alongside a removed
            // Content-Encoding would describe neither what arrived nor what was delivered.
            Response head = client.prepareHead(url("/head-encoded")).execute().get(10, SECONDS);
            assertEquals(200, head.getStatusCode());
            assertNull(head.getHeader("content-length"));
            assertNull(head.getHeader("content-encoding"));
        }
    }

    @Test
    public void matchingContentLengthIsDelivered() throws Exception {
        try (AsyncHttpClient client = client()) {
            Response plain = client.prepareGet(url("/plain")).execute().get(10, SECONDS);
            assertEquals(200, plain.getStatusCode());
            assertEquals("abc", plain.getResponseBody());

            // A decompressed body is longer than the declared length, which describes the compressed one, so
            // the header is dropped on the way through and the check has nothing left to contradict.
            Response compressed = client.prepareGet(url("/gzip")).execute().get(10, SECONDS);
            assertEquals(200, compressed.getStatusCode());
            assertEquals("hello", compressed.getResponseBody());
        }
    }
}
