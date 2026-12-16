/*
 *    Copyright (c) 2023 AsyncHttpClient Project. All rights reserved.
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
package org.asynchttpclient.spnego;

import io.netty.handler.codec.http.HttpHeaders;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.commons.io.FileUtils;
import org.apache.kerby.kerberos.kerb.server.SimpleKdcServer;
import org.asynchttpclient.AbstractBasicTest;
import org.asynchttpclient.AsyncHandler;
import org.asynchttpclient.AsyncHttpClient;
import org.asynchttpclient.HttpResponseBodyPart;
import org.asynchttpclient.HttpResponseStatus;
import org.asynchttpclient.Realm;
import org.asynchttpclient.Realm.AuthScheme;
import org.asynchttpclient.ResponseBodyControl;
import org.asynchttpclient.proxy.ProxyServer;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.handler.AbstractHandler;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

import static java.util.Collections.singletonList;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.asynchttpclient.Dsl.asyncHttpClient;
import static org.asynchttpclient.Dsl.config;
import static org.asynchttpclient.Dsl.proxyServer;
import static org.asynchttpclient.Dsl.realm;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class SpnegoEngineTest extends AbstractBasicTest {
    private static final String NTLM_TYPE_1 = "TlRMTVNTUAAB";
    private static final String NTLM_TYPE_2 = "TlRMTVNTUAACAAAAAAAAACgAAAABggAAU3J2Tm9uY2UAAAAAAAAAAA==";

    private final Queue<String> originCredentials = new ConcurrentLinkedQueue<>();
    private final Queue<String> proxyCredentials = new ConcurrentLinkedQueue<>();

    private SimpleKdcServer kerbyServer;

    private String basedir;
    private String alice;
    private String bob;
    private File aliceKeytab;
    private File bobKeytab;
    private File loginConfig;

    @BeforeEach
    public void startServers() throws Exception {
        basedir = System.getProperty("basedir");
        if (basedir == null) {
            basedir = new File(".").getCanonicalPath();
        }

        // System.setProperty("sun.security.krb5.debug", "true");
        System.setProperty("java.security.krb5.conf",
                new File(basedir + File.separator + "target" + File.separator + "krb5.conf").getCanonicalPath());
        loginConfig = new File(basedir + File.separator + "target" + File.separator + "kerberos.jaas");
        System.setProperty("java.security.auth.login.config", loginConfig.getCanonicalPath());

        kerbyServer = new SimpleKdcServer();

        kerbyServer.setKdcRealm("service.ws.apache.org");
        kerbyServer.setAllowUdp(false);
        kerbyServer.setWorkDir(new File(basedir, "target"));

        //kerbyServer.setInnerKdcImpl(new NettyKdcServerImpl(kerbyServer.getKdcSetting()));

        kerbyServer.init();

        // Create principals
        alice = "alice@service.ws.apache.org";
        bob = "bob/service.ws.apache.org@service.ws.apache.org";

        kerbyServer.createPrincipal(alice, "alice");
        kerbyServer.createPrincipal(bob, "bob");

        aliceKeytab = new File(basedir + File.separator + "target" + File.separator + "alice.keytab");
        bobKeytab = new File(basedir + File.separator + "target" + File.separator + "bob.keytab");
        kerbyServer.exportPrincipal(alice, aliceKeytab);
        kerbyServer.exportPrincipal(bob, bobKeytab);

        kerbyServer.start();

        FileUtils.copyInputStreamToFile(SpnegoEngine.class.getResourceAsStream("/kerberos.jaas"), loginConfig);
    }

    @Test
    public void testSpnegoGenerateTokenWithUsernamePassword() throws Exception {
        SpnegoEngine spnegoEngine = new SpnegoEngine("alice",
                "alice",
                "bob",
                "service.ws.apache.org",
                false,
                null,
                "alice",
                null);
        String token = spnegoEngine.generateToken("localhost");
        assertNotNull(token);
        assertTrue(token.startsWith("YII"));
    }

    @Test
    public void testSpnegoGenerateTokenWithNullPasswordFail() {
        SpnegoEngine spnegoEngine = new SpnegoEngine("alice",
                null,
                "bob",
                "service.ws.apache.org",
                false,
                null,
                "alice",
                null);
        assertThrows(SpnegoEngineException.class, () -> spnegoEngine.generateToken("localhost"), "No password provided");
    }

    @Test
    public void testSpnegoGenerateTokenWithUsernamePasswordFail() throws Exception {
        SpnegoEngine spnegoEngine = new SpnegoEngine("alice",
                "wrong password",
                "bob",
                "service.ws.apache.org",
                false,
                null,
                "alice",
                null);
        assertThrows(SpnegoEngineException.class, () -> spnegoEngine.generateToken("localhost"));
    }

    @Test
    public void testSpnegoGenerateTokenWithCustomLoginConfig() throws Exception {
        Map<String, String> loginConfig = new HashMap<>();
        loginConfig.put("useKeyTab", "true");
        loginConfig.put("storeKey", "true");
        loginConfig.put("refreshKrb5Config", "true");
        loginConfig.put("keyTab", aliceKeytab.getCanonicalPath());
        loginConfig.put("principal", alice);
        loginConfig.put("debug", String.valueOf(true));
        SpnegoEngine spnegoEngine = new SpnegoEngine(null,
                null,
                "bob",
                "service.ws.apache.org",
                false,
                loginConfig,
                null,
                null);

        String token = spnegoEngine.generateToken("localhost");
        assertNotNull(token);
        assertTrue(token.startsWith("YII"));
    }

    @Test
    public void testGetCompleteServicePrincipalName() throws Exception {
        {
            SpnegoEngine spnegoEngine = new SpnegoEngine(null,
                    null,
                    "bob",
                    "service.ws.apache.org",
                    false,
                    null,
                    null,
                    null);
            assertEquals("bob@service.ws.apache.org", spnegoEngine.getCompleteServicePrincipalName("localhost"));
        }
        {
            SpnegoEngine spnegoEngine = new SpnegoEngine(null,
                    null,
                    null,
                    "service.ws.apache.org",
                    true,
                    null,
                    null,
                    null);
            assertTrue(spnegoEngine.getCompleteServicePrincipalName("localhost").startsWith("HTTP@"));
        }
        {
            SpnegoEngine spnegoEngine = new SpnegoEngine(null,
                    null,
                    null,
                    "service.ws.apache.org",
                    false,
                    null,
                    null,
                    null);
            assertEquals("HTTP@localhost", spnegoEngine.getCompleteServicePrincipalName("localhost"));
        }
    }

    /**
     * Answers every request with both a Negotiate and an NTLM challenge, and drives an NTLM handshake it is
     * offered one more round, so a client that switched schemes goes on to put a response over the challenge
     * below on the wire.
     */
    @Override
    public AbstractHandler configureHandler() {
        return new AbstractHandler() {
            @Override
            public void handle(String target, Request baseRequest, HttpServletRequest request,
                               HttpServletResponse response) {
                boolean proxied = "/proxied".equals(target);
                String header = proxied ? "Proxy-Authenticate" : "WWW-Authenticate";
                int status = proxied ? HttpServletResponse.SC_PROXY_AUTHENTICATION_REQUIRED
                        : HttpServletResponse.SC_UNAUTHORIZED;
                String credentials = request.getHeader(proxied ? "Proxy-Authorization" : "Authorization");

                if (credentials == null) {
                    response.setStatus(status);
                    response.addHeader(header, "Negotiate");
                    response.addHeader(header, "NTLM");
                } else {
                    (proxied ? proxyCredentials : originCredentials).add(credentials);
                    if (credentials.startsWith("NTLM " + NTLM_TYPE_1)) {
                        response.setStatus(status);
                        response.addHeader(header, "NTLM " + NTLM_TYPE_2);
                    }
                }
                response.setContentLength(0);
                baseRequest.setHandled(true);
            }
        };
    }

    private static Realm.Builder negotiateRealm() {
        // The password is wrong, so minting the Negotiate token fails against the KDC above.
        return realm(AuthScheme.SPNEGO, "alice", "wrong password")
                .setServicePrincipalName("bob")
                .setRealmName("service.ws.apache.org")
                .setLoginContextName("alice");
    }

    private static @Nullable Throwable failureOf(Future<?> future) throws Exception {
        try {
            future.get(TIMEOUT, SECONDS);
            return null;
        } catch (ExecutionException e) {
            return e.getCause();
        }
    }

    /**
     * Records the response callbacks so a test can assert the handler is told nothing once the request has
     * failed. The failure releases the caller of {@code get()} before the event loop is done with the
     * response, so {@link #eventsAfterCallback()} gives a late callback time to land before reading them.
     */
    private static final class RecordingHandler implements AsyncHandler<Void> {
        private final Queue<String> events = new ConcurrentLinkedQueue<>();
        private final CountDownLatch responseCallback = new CountDownLatch(1);

        private State record(String event) {
            events.add(event);
            responseCallback.countDown();
            return State.CONTINUE;
        }

        List<String> eventsAfterCallback() throws InterruptedException {
            responseCallback.await(1, SECONDS);
            return new ArrayList<>(events);
        }

        @Override
        public State onStatusReceived(HttpResponseStatus responseStatus) {
            return record("onStatusReceived");
        }

        @Override
        public State onHeadersReceived(HttpHeaders headers) {
            return record("onHeadersReceived");
        }

        @Override
        public State onResponseBodyStart(ResponseBodyControl control) {
            return record("onResponseBodyStart");
        }

        @Override
        public State onBodyPartReceived(HttpResponseBodyPart bodyPart) {
            return record("onBodyPartReceived");
        }

        @Override
        public State onTrailingHeadersReceived(HttpHeaders headers) {
            return record("onTrailingHeadersReceived");
        }

        @Override
        public void onThrowable(Throwable t) {
            events.add("onThrowable");
        }

        @Override
        public @Nullable Void onCompleted() {
            record("onCompleted");
            return null;
        }
    }

    @Test
    public void negotiateRealmDoesNotAnswer401WithNtlm() throws Exception {
        RecordingHandler handler = new RecordingHandler();
        try (AsyncHttpClient client = asyncHttpClient(config().setRealm(negotiateRealm()))) {
            Throwable failure = failureOf(client.prepareGet(getTargetUrl()).execute(handler));
            assertTrue(originCredentials.isEmpty(), () -> "answered the 401 with " + originCredentials);
            assertInstanceOf(SpnegoEngineException.class, failure);
            assertEquals(singletonList("onThrowable"), handler.eventsAfterCallback(),
                    "the handler must see nothing after onThrowable");
        }
    }

    @Test
    public void negotiateProxyRealmDoesNotAnswer407WithNtlm() throws Exception {
        ProxyServer proxy = proxyServer("localhost", port2).setRealm(negotiateRealm()).build();
        RecordingHandler handler = new RecordingHandler();
        try (AsyncHttpClient client = asyncHttpClient()) {
            Throwable failure = failureOf(client.prepareGet("http://localhost:" + port1 + "/proxied")
                    .setProxyServer(proxy)
                    .execute(handler));
            assertTrue(proxyCredentials.isEmpty(), () -> "answered the 407 with " + proxyCredentials);
            assertInstanceOf(SpnegoEngineException.class, failure);
            assertEquals(singletonList("onThrowable"), handler.eventsAfterCallback(),
                    "the handler must see nothing after onThrowable");
        }
    }

    @AfterEach
    public void cleanup() throws Exception {
        if (kerbyServer != null) {
            kerbyServer.stop();
        }
        FileUtils.deleteQuietly(aliceKeytab);
        FileUtils.deleteQuietly(bobKeytab);
        FileUtils.deleteQuietly(loginConfig);
        originCredentials.clear();
        proxyCredentials.clear();
    }
}
