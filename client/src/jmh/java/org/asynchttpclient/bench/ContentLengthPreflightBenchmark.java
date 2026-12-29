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
package org.asynchttpclient.bench;

import org.asynchttpclient.AsyncHttpClientConfig;
import org.asynchttpclient.DefaultAsyncHttpClientConfig;
import org.asynchttpclient.Realm;
import org.asynchttpclient.Request;
import org.asynchttpclient.RequestBuilder;
import org.asynchttpclient.netty.request.NettyRequest;
import org.asynchttpclient.netty.request.NettyRequestFactory;
import org.asynchttpclient.proxy.ProxyServer;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.Charset;
import java.util.concurrent.TimeUnit;

import static io.netty.handler.codec.http.HttpHeaderNames.CONTENT_LENGTH;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.asynchttpclient.util.HttpUtils.urlEncodeFormParams;

/**
 * The check NettyRequestSender runs on a caller's {@code Content-Length} header before it takes a pooled connection,
 * for a String or form body, alone and followed by the build of the request, as NettyRequestSender does for one
 * attempt. Run the same benchmark before and after a change to the check.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class ContentLengthPreflightBenchmark {

    private static final MethodHandle CHECK_CONTENT_LENGTH;
    private static final MethodHandle NEW_NETTY_REQUEST;

    static {
        try {
            // Typed alike on a revision whose check returns nothing (null) and has no overload taking its bytes
            // (dropped), so the same benchmark runs before and after.
            Method check = NettyRequestFactory.class.getDeclaredMethod("checkContentLength", Request.class);
            check.setAccessible(true);
            CHECK_CONTENT_LENGTH = MethodHandles.lookup().unreflect(check)
                    .asType(MethodType.methodType(byte[].class, Request.class));
            MethodHandle build;
            try {
                Method method = NettyRequestFactory.class.getDeclaredMethod("newNettyRequest", Request.class, boolean.class,
                        ProxyServer.class, Realm.class, Realm.class, byte[].class);
                method.setAccessible(true);
                build = MethodHandles.lookup().unreflect(method);
            } catch (NoSuchMethodException e) {
                Method method = NettyRequestFactory.class.getDeclaredMethod("newNettyRequest", Request.class, boolean.class,
                        ProxyServer.class, Realm.class, Realm.class);
                build = MethodHandles.dropArguments(MethodHandles.lookup().unreflect(method), 6, byte[].class);
            }
            NEW_NETTY_REQUEST = build;
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }


    @Param({"string", "form"})
    public String body;

    // In chars of the text before encoding.
    @Param({"200", "65536"})
    public int length;

    /**
     * ascii: 7-bit text; multibyte: Cyrillic text, 2 bytes per char in UTF-8 and 6 chars per char in a form.
     */
    @Param({"ascii", "multibyte"})
    public String text;

    private Request request;
    private NettyRequestFactory factory;

    @Setup(Level.Trial)
    public void setup() throws ReflectiveOperationException {
        Constructor<NettyRequestFactory> constructor = NettyRequestFactory.class.getDeclaredConstructor(AsyncHttpClientConfig.class);
        constructor.setAccessible(true);
        factory = constructor.newInstance(new DefaultAsyncHttpClientConfig.Builder().build());

        String unit = "ascii".equals(text) ? "{\"id\":12345,\"name\":\"value\"} " : "\u043f\u0440\u0438\u0432\u0435\u0442 ";
        StringBuilder sb = new StringBuilder(length + unit.length());
        while (sb.length() < length) {
            sb.append(unit);
        }
        sb.setLength(length);
        String content = sb.toString();
        Charset charset = UTF_8;

        RequestBuilder builder = new RequestBuilder("POST").setUrl("http://localhost/").setCharset(charset);
        long bodyLength;
        if ("string".equals(body)) {
            builder.setBody(content);
            bodyLength = content.getBytes(charset).length;
        } else {
            builder.addFormParam("field", content);
            bodyLength = urlEncodeFormParams(builder.build().getFormParams(), charset).remaining();
        }
        request = builder.setHeader(CONTENT_LENGTH, bodyLength).build();
    }

    @Benchmark
    public void checkContentLength() throws Throwable {
        byte[] unused = (byte[]) CHECK_CONTENT_LENGTH.invokeExact(request);
    }

    @Benchmark
    public void checkContentLengthAndBuild() throws Throwable {
        byte[] stringBytes = (byte[]) CHECK_CONTENT_LENGTH.invokeExact(request);
        NettyRequest built = (NettyRequest) NEW_NETTY_REQUEST.invokeExact(factory, request, false, (ProxyServer) null,
                (Realm) null, (Realm) null, stringBytes);
        built.release();
    }
}
