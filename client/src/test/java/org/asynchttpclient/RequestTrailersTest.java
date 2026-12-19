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

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.LastHttpContent;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.asynchttpclient.netty.request.NettyRequest;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.handler.AbstractHandler;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.asynchttpclient.Dsl.asyncHttpClient;
import static org.asynchttpclient.Dsl.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A request sent as a full message can still be switched to chunked encoding before it is written, by the
 * {@link AsyncHandler#onRequestSend} callback or by an outbound handler of the additional channel initializer, and the
 * trailers added at that point reach the server.
 */
public class RequestTrailersTest extends AbstractBasicTest {

    @Override
    public AbstractHandler configureHandler() {
        return new TrailerEchoHandler();
    }

    @Test
    public void bodylessRequestSwitchedToChunkedInOnRequestSendSendsTrailer() throws Exception {
        try (AsyncHttpClient client = asyncHttpClient()) {
            Response response = client.prepareGet(getTargetUrl())
                    .execute(new AsyncCompletionHandlerBase() {
                        @Override
                        public void onRequestSend(NettyRequest request) {
                            addChunkedTrailer(request.getHttpRequest());
                        }
                    }).get(TIMEOUT, SECONDS);

            assertTrailerReceived(response, "");
        }
    }

    @Test
    public void directBodyRequestSwitchedToChunkedInOnRequestSendSendsTrailer() throws Exception {
        try (AsyncHttpClient client = asyncHttpClient()) {
            Response response = client.preparePost(getTargetUrl())
                    .setBody("hello".getBytes(UTF_8))
                    .execute(new AsyncCompletionHandlerBase() {
                        @Override
                        public void onRequestSend(NettyRequest request) {
                            addChunkedTrailer(request.getHttpRequest());
                        }
                    }).get(TIMEOUT, SECONDS);

            assertTrailerReceived(response, "hello");
        }
    }

    @Test
    public void directBodyRequestSwitchedToChunkedByOutboundHandlerSendsTrailer() throws Exception {
        DefaultAsyncHttpClientConfig.Builder config = config()
                .setHttpAdditionalChannelInitializer(channel -> channel.pipeline().addLast(new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                        if (msg instanceof FullHttpRequest) {
                            addChunkedTrailer((FullHttpRequest) msg);
                        }
                        super.write(ctx, msg, promise);
                    }
                }));

        try (AsyncHttpClient client = asyncHttpClient(config)) {
            Response response = client.preparePost(getTargetUrl())
                    .setBody("hello".getBytes(UTF_8))
                    .execute().get(TIMEOUT, SECONDS);

            assertTrailerReceived(response, "hello");
        }
    }

    private static void addChunkedTrailer(HttpRequest request) {
        HttpUtil.setTransferEncodingChunked(request, true);
        ((LastHttpContent) request).trailingHeaders().add("X-Checksum", "abc123");
    }

    private static void assertTrailerReceived(Response response, String body) {
        assertEquals(200, response.getStatusCode());
        assertEquals("chunked", response.getHeader("X-Transfer-Encoding"));
        assertNull(response.getHeader("X-Content-Length"));
        assertEquals("abc123", response.getHeader("X-Trailer-Checksum"));
        assertEquals(body, response.getResponseBody());
    }

    private static class TrailerEchoHandler extends AbstractHandler {

        @Override
        public void handle(String target, Request baseRequest, HttpServletRequest request, HttpServletResponse response) throws IOException {
            byte[] body;
            try (InputStream in = request.getInputStream()) {
                body = in.readAllBytes();
            }
            response.setStatus(200);
            String transferEncoding = request.getHeader("Transfer-Encoding");
            if (transferEncoding != null) {
                response.setHeader("X-Transfer-Encoding", transferEncoding);
            }
            String contentLength = request.getHeader("Content-Length");
            if (contentLength != null) {
                response.setHeader("X-Content-Length", contentLength);
            }
            Map<String, String> trailers = request.getTrailerFields();
            String checksum = trailers.get("x-checksum");
            if (checksum != null) {
                response.setHeader("X-Trailer-Checksum", checksum);
            }
            response.setContentLength(body.length);
            response.getOutputStream().write(body);
            response.getOutputStream().flush();
            baseRequest.setHandled(true);
        }
    }
}
