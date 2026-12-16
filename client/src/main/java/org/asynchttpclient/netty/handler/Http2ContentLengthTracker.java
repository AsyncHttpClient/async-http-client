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
package org.asynchttpclient.netty.handler;

import io.netty.channel.Channel;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.util.Attribute;
import io.netty.util.AttributeKey;
import org.jetbrains.annotations.Nullable;

/**
 * Per-stream record of the {@code Content-Length} a response declared and whether any content arrived for it.
 * <p>
 * Netty's decoder keeps its own running total and fails a stream whose DATA frames contradict the declared
 * length, but {@code ContentLength.increaseReceivedBytes} returns early on {@code seen == 0 && !server}, to
 * let a HEAD response through. On a client every response that carried no content at all therefore escapes
 * the check, whichever frame ended the stream, so AHC has to cover that one case itself.
 * <p>
 * Only "declared content, received none" is tracked, never a partial count: once a single byte arrives
 * Netty's own check takes over, and a count kept here would be of decompressed bytes, which a declared
 * length describing the compressed body is not meant to match.
 * <p>
 * Lives on the stream child channel, which both {@link Http2ContentDecompressor} and the sharable
 * {@link Http2Handler} share and which is single-use per stream.
 */
final class Http2ContentLengthTracker {

    private static final AttributeKey<Http2ContentLengthTracker> ATTRIBUTE_KEY =
            AttributeKey.valueOf("http2ContentLengthTracker");

    private long declaredContentLength = -1L;
    private boolean contentReceived;

    static Http2ContentLengthTracker of(Channel streamChannel) {
        Attribute<Http2ContentLengthTracker> attribute = streamChannel.attr(ATTRIBUTE_KEY);
        Http2ContentLengthTracker tracker = attribute.get();
        if (tracker == null) {
            tracker = new Http2ContentLengthTracker();
            attribute.set(tracker);
        }
        return tracker;
    }

    /**
     * Keeps a declared length that is about to be removed from the response headers, so the framing check
     * can still see a length the application must not: once a body is decompressed on the way through, the
     * declared length describes the compressed bytes and no longer describes what is delivered.
     */
    void stashRemovedContentLength(@Nullable CharSequence contentLength) {
        declaredContentLength = parse(contentLength);
    }

    /**
     * Records what the final response HEADERS promised. A length that does not describe this response's own
     * content is not a promise of content: {@code Content-Length} in a response to HEAD is the length the
     * same request would have returned as a GET (RFC 9110 section 9.3.2), and a 304 may repeat the header
     * fields of the 200 it stands in for (RFC 9110 section 15.4.5). A 204 must not carry the header at all,
     * so one that does is left alone rather than failed over.
     */
    void onResponseHeaders(int statusCode, @Nullable CharSequence contentLength, boolean headRequest) {
        if (statusCode < 200) {
            // Interim response; its headers say nothing about the content of the final one.
            return;
        }
        if (contentLength != null) {
            declaredContentLength = parse(contentLength);
        }
        // A null here is not an absent header: Http2ContentDecompressor removes Content-Length when it
        // installs a decoder, having stashed the value above, so leave that stash in place.
        if (headRequest || statusCode == HttpResponseStatus.NO_CONTENT.code()
                || statusCode == HttpResponseStatus.NOT_MODIFIED.code()) {
            declaredContentLength = -1L;
        }
    }

    void contentReceived() {
        contentReceived = true;
    }

    /**
     * Whether the response promised content and the stream is ending without any of it having arrived.
     */
    boolean contentWithheld() {
        return declaredContentLength > 0L && !contentReceived;
    }

    long declaredContentLength() {
        return declaredContentLength;
    }

    /**
     * A value that is not a length promises nothing and is passed through like any other header AHC does not
     * interpret. Netty normalizes a duplicated Content-Length and fails a contradictory one upstream.
     */
    private static long parse(@Nullable CharSequence contentLength) {
        if (contentLength == null) {
            return -1L;
        }
        try {
            return Long.parseLong(contentLength.toString().trim());
        } catch (NumberFormatException e) {
            return -1L;
        }
    }
}
