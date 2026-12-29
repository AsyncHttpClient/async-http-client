/*
 *    Copyright (c) 2015-2023 AsyncHttpClient Project. All rights reserved.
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
package org.asynchttpclient.uri;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class UriParserTest {

    private static void assertUriEquals(UriParser parser, URI uri) {
        assertEquals(uri.getScheme(), parser.scheme);
        assertEquals(uri.getUserInfo(), parser.userInfo);
        assertEquals(uri.getHost(), parser.host);
        assertEquals(uri.getPort(), parser.port);
        assertEquals(uri.getPath(), parser.path);
        assertEquals(uri.getQuery(), parser.query);
    }

    private static void validateAgainstAbsoluteURI(String url) {
        final UriParser parser = UriParser.parse(null, url);
        assertUriEquals(parser, URI.create(url));
    }

    private static void validateAgainstRelativeURI(Uri uriContext, String urlContext, String url) {
        final UriParser parser = UriParser.parse(uriContext, url);
        assertUriEquals(parser, URI.create(urlContext).resolve(URI.create(url)));
    }

    @Test
    public void testUrlWithPathAndQuery() {
        validateAgainstAbsoluteURI("http://example.com:8080/test?q=1");
    }

    @Test
    public void testFragmentTryingToTrickAuthorityAsBasicAuthCredentials() {
        validateAgainstAbsoluteURI("http://1.2.3.4:81#@5.6.7.8:82/aaa/b?q=xxx");
    }

    @Test
    public void testUrlHasLeadingAndTrailingWhiteSpace() {
        String url = "  http://user@example.com:8080/test?q=1  ";
        final UriParser parser = UriParser.parse(null, url);
        assertUriEquals(parser, URI.create(url.trim()));
    }

    @Test
    public void testResolveAbsoluteUriAgainstContext() {
        Uri context = new Uri("https", null, "example.com", 80, "/path", "", null);
        validateAgainstRelativeURI(context, "https://example.com:80/path", "http://example.com/path");
    }

    @Test
    public void testRootRelativePath() {
        Uri context = new Uri("https", null, "example.com", 80, "/path", "q=2", null);
        validateAgainstRelativeURI(context, "https://example.com:80/path?q=2", "/relativeUrl");
    }

    @Test
    public void testCurrentDirRelativePath() {
        Uri context = new Uri("https", null, "example.com", 80, "/foo/bar", "q=2", null);
        validateAgainstRelativeURI(context, "https://example.com:80/foo/bar?q=2", "relativeUrl");
    }

    @Test
    public void testFragmentOnly() {
        Uri context = new Uri("https", null, "example.com", 80, "/path", "q=2", null);
        validateAgainstRelativeURI(context, "https://example.com:80/path?q=2", "#test");
    }

    @Test
    public void testRelativeUrlWithQuery() {
        Uri context = new Uri("https", null, "example.com", 80, "/path", "q=2", null);
        validateAgainstRelativeURI(context, "https://example.com:80/path?q=2", "/relativePath?q=3");
    }

    @Test
    public void testRelativeUrlWithQueryOnly() {
        Uri context = new Uri("https", null, "example.com", 80, "/path", "q=2", null);
        validateAgainstRelativeURI(context, "https://example.com:80/path?q=2", "?q=3");
    }

    @Test
    public void testRelativeURLWithDots() {
        Uri context = new Uri("https", null, "example.com", 80, "/path", "q=2", null);
        validateAgainstRelativeURI(context, "https://example.com:80/path?q=2", "./relative/./url");
    }

    @Test
    public void testRelativeURLWithTwoEmbeddedDots() {
        Uri context = new Uri("https", null, "example.com", 80, "/path", "q=2", null);
        validateAgainstRelativeURI(context, "https://example.com:80/path?q=2", "./relative/../url");
    }

    @Test
    public void testRelativeURLWithTwoTrailingDots() {
        Uri context = new Uri("https", null, "example.com", 80, "/path", "q=2", null);
        validateAgainstRelativeURI(context, "https://example.com:80/path?q=2", "./relative/url/..");
    }

    @Test
    public void testRelativeURLWithOneTrailingDot() {
        Uri context = new Uri("https", null, "example.com", 80, "/path", "q=2", null);
        validateAgainstRelativeURI(context, "https://example.com:80/path?q=2", "./relative/url/.");
    }

    private static UriParser parse(String url) {
        return UriParser.parse(null, url);
    }

    @Test
    public void testMixedCaseSchemesAreLowerCased() {
        assertEquals("http", parse("HTTP://example.com/").scheme);
        assertEquals("https", parse("Https://example.com/").scheme);
        assertEquals("ws", parse("wS://example.com/").scheme);
        assertEquals("wss", parse("WsS://example.com/").scheme);
        assertEquals("ftp", parse("FTP://example.com/").scheme);
        assertEquals("http", parse("url:HtTp://example.com/").scheme);
    }

    @Test
    public void testUnusualSchemes() {
        assertEquals("a1b2", parse("A1b2://example.com/").scheme);
        assertEquals("httpss", parse("httpss://example.com/").scheme);
        assertEquals("htt", parse("htt://example.com/").scheme);
        // Non-ASCII letters pass isValidProtocol; only ASCII may fold to a well-known scheme.
        assertEquals("\u00e4bc", parse("\u00c4BC://example.com/").scheme);
        assertEquals("http\u017f", parse("http\u017f://example.com/").scheme);
        assertEquals("ws\u017f", parse("WS\u017f://example.com/").scheme);
        assertEquals("a\u0661", parse("A\u0661://example.com/").scheme);
    }

    @Test
    public void testSchemeLowerCasingDoesNotDependOnTheDefaultLocale() {
        Locale original = Locale.getDefault();
        try {
            Locale.setDefault(new Locale("tr", "TR"));
            assertEquals("file", parse("FILE://example.com/").scheme);
            assertEquals("https", parse("HTTPS://example.com/").scheme);
        } finally {
            Locale.setDefault(original);
        }
    }

    @Test
    public void testInvalidSchemeCandidatesAreNotSchemes() {
        assertNull(parse("git+ssh://example.com/").scheme);
        assertNull(parse("a1.b-c://example.com/").scheme);
        assertNull(parse("1http://example.com/").scheme);
        assertNull(parse("://example.com/").scheme);
        assertNull(parse("/path:x").scheme);
        assertEquals("/a1.b-c:x", parse("a1.b-c:x").path);
    }

    @Test
    public void testExplicitPorts() {
        assertEquals(0, parse("http://example.com:0/").port);
        assertEquals(65535, parse("http://example.com:65535/").port);
        assertEquals(8080, parse("http://user@example.com:8080/").port);
        assertEquals(80, parse("http://example.com:+80/").port);
        assertEquals(-1, parse("http://example.com:-1/").port);
        assertEquals(80, parse("http://example.com:\u0668\u0660/").port);

        UriParser emptyPort = parse("http://example.com:/path");
        assertEquals(-1, emptyPort.port);
        assertEquals("example.com", emptyPort.host);
    }

    @Test
    public void testIpv6Ports() {
        UriParser noPort = parse("http://[::1]/path");
        assertEquals("[::1]", noPort.host);
        assertEquals(-1, noPort.port);

        UriParser withPort = parse("http://[::1]:8080/path");
        assertEquals("[::1]", withPort.host);
        assertEquals(8080, withPort.port);

        UriParser emptyPort = parse("http://[::1]:/path");
        assertEquals("[::1]", emptyPort.host);
        assertEquals(-1, emptyPort.port);
    }

    @Test
    public void testMalformedPorts() {
        assertEquals("For input string: \"abc\"",
                assertThrows(NumberFormatException.class, () -> parse("http://example.com:abc/")).getMessage());
        assertEquals("For input string: \"99999999999\"",
                assertThrows(NumberFormatException.class, () -> parse("http://example.com:99999999999/")).getMessage());
        assertEquals("For input string: \"+\"",
                assertThrows(NumberFormatException.class, () -> parse("http://example.com:+/")).getMessage());
        assertEquals("For input string: \"abc\"",
                assertThrows(NumberFormatException.class, () -> parse("http://[::1]:abc/")).getMessage());
        assertEquals("Invalid port number :-2",
                assertThrows(IllegalArgumentException.class, () -> parse("http://example.com:-2/")).getMessage());
    }
}
