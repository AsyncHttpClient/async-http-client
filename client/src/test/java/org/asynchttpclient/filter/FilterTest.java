/*
 * Copyright (c) 2010-2012 Sonatype, Inc. All rights reserved.
 *
 * This program is licensed to you under the Apache License Version 2.0,
 * and you may not use this file except in compliance with the Apache License Version 2.0.
 * You may obtain a copy of the Apache License Version 2.0 at http://www.apache.org/licenses/LICENSE-2.0.
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the Apache License Version 2.0 is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the Apache License Version 2.0 for the specific language governing permissions and limitations there under.
 */
package org.asynchttpclient.filter;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.asynchttpclient.AbstractBasicTest;
import org.asynchttpclient.AsyncCompletionHandlerBase;
import org.asynchttpclient.AsyncHttpClient;
import org.asynchttpclient.Response;
import org.asynchttpclient.exception.FilterException;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.handler.AbstractHandler;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.asynchttpclient.Dsl.asyncHttpClient;
import static org.asynchttpclient.Dsl.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class FilterTest extends AbstractBasicTest {

    @Override
    public AbstractHandler configureHandler() throws Exception {
        return new BasicHandler();
    }

    @Override
    public String getTargetUrl() {
        return String.format("http://localhost:%d/foo/test", port1);
    }

    @Test
    public void basicTest() throws Exception {
        try (AsyncHttpClient c = asyncHttpClient(config().addRequestFilter(new ThrottleRequestFilter(100)))) {
            Response response = c.preparePost(getTargetUrl()).execute().get();
            assertNotNull(response);
            assertEquals(200, response.getStatusCode());
        }
    }

    @Test
    public void loadThrottleTest() throws Exception {
        try (AsyncHttpClient c = asyncHttpClient(config().addRequestFilter(new ThrottleRequestFilter(10)))) {
            List<Future<Response>> futures = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                futures.add(c.preparePost(getTargetUrl()).execute());
            }

            for (Future<Response> future : futures) {
                Response r = future.get();
                assertNotNull(r);
                assertEquals(200, r.getStatusCode());
            }
        }
    }

    @Test
    public void maxConnectionsText() throws Exception {
        try (AsyncHttpClient client = asyncHttpClient(config().addRequestFilter(new ThrottleRequestFilter(0, 1000)))) {
            assertThrows(Exception.class, () -> client.preparePost(getTargetUrl()).execute().get());
        }
    }

    @Test
    public void throttlePermitIsReleasedWhenALaterRequestFilterFails() throws Exception {
        final AtomicBoolean refuse = new AtomicBoolean(true);
        RequestFilter refusingFilter = new RequestFilter() {
            @Override
            public <T> FilterContext<T> filter(FilterContext<T> ctx) throws FilterException {
                if (refuse.getAndSet(false)) {
                    throw new FilterException("refused");
                }
                return ctx;
            }
        };

        try (AsyncHttpClient client = asyncHttpClient(config()
                .addRequestFilter(new ThrottleRequestFilter(1, 100))
                .addRequestFilter(refusingFilter))) {
            assertThrows(ExecutionException.class, () -> client.preparePost(getTargetUrl()).execute().get());
            assertEquals(200, client.preparePost(getTargetUrl()).execute().get().getStatusCode());
        }
    }

    @Test
    public void throttlePermitIsReleasedWhenALaterRequestFilterThrowsAnError() throws Exception {
        final AtomicBoolean fail = new AtomicBoolean(true);
        RequestFilter failingFilter = new RequestFilter() {
            @Override
            public <T> FilterContext<T> filter(FilterContext<T> ctx) {
                if (fail.getAndSet(false)) {
                    throw new StackOverflowError();
                }
                return ctx;
            }
        };

        try (AsyncHttpClient client = asyncHttpClient(config()
                .addRequestFilter(new ThrottleRequestFilter(1, 100))
                .addRequestFilter(failingFilter))) {
            assertThrows(StackOverflowError.class, () -> client.preparePost(getTargetUrl()).execute());
            assertEquals(200, client.preparePost(getTargetUrl()).execute().get().getStatusCode());
        }
    }

    @Test
    public void throttlePermitIsReleasedWhenAHandlerCallbackThrowsAnError() throws Exception {
        try (AsyncHttpClient client = asyncHttpClient(config().addRequestFilter(new ThrottleRequestFilter(1, 100)))) {
            Response response = client.preparePost(getTargetUrl()).execute(new AsyncCompletionHandlerBase() {
                @Override
                public void onConnectionPoolAttempt() {
                    throw new StackOverflowError();
                }
            }).get();
            assertEquals(200, response.getStatusCode());
            assertEquals(200, client.preparePost(getTargetUrl()).execute().get().getStatusCode());
        }
    }

    @Test
    public void throttlePermitIsReleasedWhenTheProxySelectorThrowsAnError() throws Exception {
        final AtomicBoolean fail = new AtomicBoolean(true);
        try (AsyncHttpClient client = asyncHttpClient(config()
                .addRequestFilter(new ThrottleRequestFilter(1, 100))
                .setProxyServerSelector(uri -> {
                    if (fail.getAndSet(false)) {
                        throw new StackOverflowError();
                    }
                    return null;
                }))) {
            assertThrows(StackOverflowError.class, () -> client.preparePost(getTargetUrl()).execute());
            assertEquals(200, client.preparePost(getTargetUrl()).execute().get().getStatusCode());
        }
    }

    @Test
    public void throttlePermitIsReleasedWhenTheHandlerCannotBeWrapped() {
        ThrottleRequestFilter filter = new ThrottleRequestFilter(1, 0);
        FilterContext<Response> ctx = new FilterContext.FilterContextBuilder<Response>(null, null).build();

        assertThrows(NullPointerException.class, () -> filter.filter(ctx));
        assertThrows(NullPointerException.class, () -> filter.filter(ctx));
    }

    @Test
    public void basicResponseFilterTest() throws Exception {

        ResponseFilter responseFilter = new ResponseFilter() {
            @Override
            public <T> FilterContext<T> filter(FilterContext<T> ctx) {
                return ctx;
            }
        };

        try (AsyncHttpClient client = asyncHttpClient(config().addResponseFilter(responseFilter))) {
            Response response = client.preparePost(getTargetUrl()).execute().get();
            assertNotNull(response);
            assertEquals(200, response.getStatusCode());
        }
    }

    @Test
    public void replayResponseFilterTest() throws Exception {
        final AtomicBoolean replay = new AtomicBoolean(true);
        ResponseFilter responseFilter = new ResponseFilter() {

            @Override
            public <T> FilterContext<T> filter(FilterContext<T> ctx) {
                if (replay.getAndSet(false)) {
                    org.asynchttpclient.Request request = ctx.getRequest().toBuilder().addHeader("X-Replay", "true").build();
                    return new FilterContext.FilterContextBuilder<T>(ctx.getAsyncHandler(), request).replayRequest(true).build();
                }
                return ctx;
            }
        };

        try (AsyncHttpClient client = asyncHttpClient(config().addResponseFilter(responseFilter))) {
            Response response = client.preparePost(getTargetUrl()).execute().get();
            assertNotNull(response);
            assertEquals(200, response.getStatusCode());
            assertEquals("true", response.getHeader("X-Replay"));
        }
    }

    @Test
    public void replayStatusCodeResponseFilterTest() throws Exception {
        final AtomicBoolean replay = new AtomicBoolean(true);
        ResponseFilter responseFilter = new ResponseFilter() {

            @Override
            public <T> FilterContext<T> filter(FilterContext<T> ctx) {
                if (ctx.getResponseStatus() != null && ctx.getResponseStatus().getStatusCode() == 200 && replay.getAndSet(false)) {
                    org.asynchttpclient.Request request = ctx.getRequest().toBuilder().addHeader("X-Replay", "true").build();
                    return new FilterContext.FilterContextBuilder<T>(ctx.getAsyncHandler(), request).replayRequest(true).build();
                }
                return ctx;
            }
        };

        try (AsyncHttpClient client = asyncHttpClient(config().addResponseFilter(responseFilter))) {
            Response response = client.preparePost(getTargetUrl()).execute().get();
            assertNotNull(response);
            assertEquals(200, response.getStatusCode());
            assertEquals("true", response.getHeader("X-Replay"));
        }
    }

    @Test
    public void replayHeaderResponseFilterTest() throws Exception {
        final AtomicBoolean replay = new AtomicBoolean(true);
        ResponseFilter responseFilter = new ResponseFilter() {
            @Override
            public <T> FilterContext<T> filter(FilterContext<T> ctx) {
                if (ctx.getResponseHeaders() != null && "Pong".equals(ctx.getResponseHeaders().get("Ping")) && replay.getAndSet(false)) {
                    org.asynchttpclient.Request request = ctx.getRequest().toBuilder().addHeader("Ping", "Pong").build();
                    return new FilterContext.FilterContextBuilder<T>(ctx.getAsyncHandler(), request).replayRequest(true).build();
                }
                return ctx;
            }
        };

        try (AsyncHttpClient client = asyncHttpClient(config().addResponseFilter(responseFilter))) {
            Response response = client.preparePost(getTargetUrl()).addHeader("Ping", "Pong").execute().get();
            assertNotNull(response);
            assertEquals(200, response.getStatusCode());
            assertEquals("Pong", response.getHeader("Ping"));
        }
    }

    private static class BasicHandler extends AbstractHandler {

        @Override
        public void handle(String s, Request r, HttpServletRequest httpRequest, HttpServletResponse httpResponse) throws IOException, ServletException {
            Enumeration<?> e = httpRequest.getHeaderNames();
            String param;
            while (e.hasMoreElements()) {
                param = e.nextElement().toString();
                httpResponse.addHeader(param, httpRequest.getHeader(param));
            }

            httpResponse.setStatus(200);
            httpResponse.getOutputStream().flush();
            httpResponse.getOutputStream().close();
        }
    }
}
