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

import io.netty.handler.codec.http.cookie.DefaultCookie;
import org.asynchttpclient.cookie.ThreadSafeCookieStore;
import org.asynchttpclient.uri.Uri;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;

import java.util.concurrent.TimeUnit;

/**
 * {@code ThreadSafeCookieStore.add(Uri, Cookie)} for a Set-Cookie
 * received over plaintext. Before storing it, the store checks every domain bucket in the jar for a
 * Secure cookie the new one would overlay, so the cost grows with the number of domains. None of
 * the stored Secure cookies is related to the new cookie's domain; from the second invocation on, the
 * new cookie replaces its own earlier copy, which sits in a bucket of its own.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class CookieStorePlaintextAddBenchmark {

    private ThreadSafeCookieStore store;
    private Uri requestUri;
    private DefaultCookie cookie;

    @Param({"1", "100", "10000"})
    public int domains;

    @Setup(Level.Trial)
    public void setup() {
        store = new ThreadSafeCookieStore();
        for (int i = 0; i < domains; i++) {
            DefaultCookie stored = new DefaultCookie("sid", "v" + i);
            stored.setPath("/");
            stored.setSecure(true);
            store.add(Uri.create("https://www.site" + i + ".com/"), stored);
        }
        requestUri = Uri.create("http://www.unrelated.org/login");
        cookie = new DefaultCookie("sid", "value");
        cookie.setPath("/");
    }

    @Benchmark
    public ThreadSafeCookieStore addPlaintext() {
        store.add(requestUri, cookie);
        return store;
    }
}
