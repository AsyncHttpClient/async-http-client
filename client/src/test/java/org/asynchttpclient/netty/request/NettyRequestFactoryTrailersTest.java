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

import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.ReferenceCountUtil;
import org.asynchttpclient.DefaultAsyncHttpClientConfig;
import org.asynchttpclient.Request;
import org.asynchttpclient.RequestBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static io.netty.handler.codec.http.HttpHeaderNames.CONTENT_LENGTH;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A request built as a full message (no body, or a body written with the request) carries empty trailers that a
 * handler can still fill in before the request is written, and request headers with the usual validation.
 */
public class NettyRequestFactoryTrailersTest {

    private final NettyRequestFactory factory = new NettyRequestFactory(new DefaultAsyncHttpClientConfig.Builder().build());
    private final List<HttpRequest> built = new ArrayList<>();

    @AfterEach
    public void releaseRequests() {
        built.forEach(ReferenceCountUtil::release);
        built.clear();
    }

    private List<HttpRequest> fullRequests() {
        Request get = new RequestBuilder("GET").setUrl("http://localhost/").build();
        Request post = new RequestBuilder("POST").setUrl("http://localhost/").setBody("hello".getBytes(UTF_8)).build();
        return Arrays.asList(newHttpRequest(get), newHttpRequest(post));
    }

    private HttpRequest newHttpRequest(Request request) {
        HttpRequest httpRequest = factory.newNettyRequest(request, false, null, null, null).getHttpRequest();
        built.add(httpRequest);
        return httpRequest;
    }

    @Test
    public void trailersAreEmptyAndMutable() {
        for (HttpRequest httpRequest : fullRequests()) {
            HttpHeaders trailers = assertInstanceOf(LastHttpContent.class, httpRequest).trailingHeaders();
            assertTrue(trailers.isEmpty(), httpRequest.method().name());
            trailers.add("X-Checksum", "abc");
            trailers.add("X-Checksum", "def");
            trailers.add("X-Other", "1");
            assertEquals(Arrays.asList("abc", "def"), trailers.getAll("X-Checksum"));
            assertEquals(3, trailers.size());
        }
    }

    @Test
    public void trailersKeepTrailerValidation() {
        for (HttpRequest httpRequest : fullRequests()) {
            HttpHeaders trailers = ((LastHttpContent) httpRequest).trailingHeaders();
            assertThrows(IllegalArgumentException.class, () -> trailers.add(CONTENT_LENGTH, "1"));
            assertThrows(IllegalArgumentException.class, () -> trailers.add("bad name", "v"));
            assertThrows(IllegalArgumentException.class, () -> trailers.add("X-Value", "a\r\nb"));
        }
    }

    @Test
    public void requestHeadersKeepValidation() {
        for (HttpRequest httpRequest : fullRequests()) {
            HttpHeaders headers = httpRequest.headers();
            assertThrows(IllegalArgumentException.class, () -> headers.add("bad name", "v"));
            assertThrows(IllegalArgumentException.class, () -> headers.set("X-Value", "a\r\nb"));
            headers.add("X-Value", "a");
            headers.add("X-Value", "b");
            assertEquals(Arrays.asList("a", "b"), headers.getAll("X-Value"));
        }
    }
}
