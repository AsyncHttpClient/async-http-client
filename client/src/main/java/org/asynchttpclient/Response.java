/*
 * Copyright 2010 Ning, Inc.
 *
 * This program is licensed to you under the Apache License, version 2.0
 * (the "License"); you may not use this file except in compliance with the
 * License.  You may obtain a copy of the License at:
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.  See the
 * License for the specific language governing permissions and limitations
 * under the License.
 *
 */
package org.asynchttpclient;

import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.cookie.Cookie;
import org.asynchttpclient.netty.NettyResponse;
import org.asynchttpclient.uri.Uri;
import org.jetbrains.annotations.Nullable;

import java.io.InputStream;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Represents the asynchronous HTTP response callback for an {@link AsyncCompletionHandler}
 */
public interface Response {
    /**
     * Returns the status code for the request.
     *
     * @return The status code
     */
    int getStatusCode();

    /**
     * Returns the status text for the request.
     *
     * @return The status text
     */
    String getStatusText();

    /**
     * Return the entire response body as a byte[].
     *
     * @return the entire response body as a byte[].
     */
    byte[] getResponseBodyAsBytes();

    /**
     * Returns the entire response body as a byte array whose storage the implementation may share with whatever
     * else holds the body.
     *
     * <p>The returned array must be treated as read-only, and the response is not its only holder. Where it is a
     * body part's own array, it is the array reachable from the part handed to
     * {@link AsyncHandler#onBodyPartReceived}, the one each
     * {@link org.asynchttpclient.handler.TransferListener} is given by a
     * {@link org.asynchttpclient.handler.TransferCompletionHandler}, the one
     * {@link HttpResponseBodyPart#getBodyByteBuffer()} wraps for a
     * {@link org.asynchttpclient.handler.resumable.ResumableListener}, and the one
     * {@link #getResponseBodyAsByteBuf()} wraps. Writing to it changes what all of those see, and a write
     * through any of them changes what this returns; it may also change what a stream from
     * {@link #getResponseBodyAsStream()} reads afterwards.
     *
     * <p>Whether anything is shared at all is not something to rely on. It depends on how the body happened to
     * arrive - how the origin chunked it, whether a proxy re-chunked it, whether it was compressed - on how the
     * client happened to read it off the wire, which varies with connection age and client configuration, and on
     * the body parts the implementation was given. The same body from the same server may be shared on one
     * response and copied on the next. Which of the two a caller gets is the peer's choice rather than the
     * caller's, so code that writes to the array can behave one way against a friendly server and another way
     * against a hostile one. No array identity is guaranteed between calls either.
     *
     * <p>A caller that needs an array it may modify should copy what it receives. {@link
     * #getResponseBodyAsBytes()} is the accessor to reach for first, but it is implemented by whoever implements
     * this interface, so read its contract rather than assuming it hands over an array of its own.
     *
     * <p>Implementation note: the default implementation of this method returns
     * {@link #getResponseBodyAsBytes()}. An implementation that leaves that default in place must not implement
     * {@code getResponseBodyAsBytes()} in terms of this method, or the two call each other. Overriding both is
     * fine.
     *
     * @return the entire response body, possibly sharing storage with the response
     */
    default byte[] getResponseBodyAsBytesView() {
        return getResponseBodyAsBytes();
    }

    /**
     * Return the entire response body as a ByteBuffer.
     *
     * @return the entire response body as a ByteBuffer.
     */
    ByteBuffer getResponseBodyAsByteBuffer();

    /**
     * Return the entire response body as a ByteBuf.
     *
     * @return the entire response body as a ByteBuf.
     */
    ByteBuf getResponseBodyAsByteBuf();

    /**
     * Returns an input stream for the response body. Note that you should not try to get this more than once, and that you should not close the stream.
     *
     * @return The input stream
     */
    InputStream getResponseBodyAsStream();

    /**
     * Return the entire response body as a String.
     *
     * @param charset the charset to use when decoding the stream
     * @return the entire response body as a String.
     */
    String getResponseBody(Charset charset);

    /**
     * Return the entire response body as a String.
     *
     * @return the entire response body as a String.
     */
    String getResponseBody();

    /**
     * Return the request {@link Uri}. Note that if the request got redirected, the value of the {@link Uri} will be the last valid redirect url.
     *
     * @return the request {@link Uri}.
     */
    Uri getUri();

    /**
     * Return the content-type header value.
     *
     * @return the content-type header value.
     */
    String getContentType();

    /**
     * @param name the header name
     * @return the first response header value
     */
    String getHeader(CharSequence name);

    /**
     * Return a {@link List} of the response header value.
     *
     * @param name the header name
     * @return the response header value
     */
    List<String> getHeaders(CharSequence name);

    HttpHeaders getHeaders();

    /**
     * Return true if the response redirects to another object.
     *
     * @return True if the response redirects to another object.
     */
    boolean isRedirected();

    /**
     * Subclasses SHOULD implement toString() in a way that identifies the response for logging.
     *
     * @return the textual representation
     */
    @Override
    String toString();

    /**
     * @return the list of {@link Cookie}.
     */
    List<Cookie> getCookies();

    /**
     * Return true if the response's status has been computed by an {@link AsyncHandler}
     *
     * @return true if the response's status has been computed by an {@link AsyncHandler}
     */
    boolean hasResponseStatus();

    /**
     * Return true if the response's headers has been computed by an {@link AsyncHandler} It will return false if the either
     * {@link AsyncHandler#onStatusReceived(HttpResponseStatus)} or {@link AsyncHandler#onHeadersReceived(HttpHeaders)} returned {@link AsyncHandler.State#ABORT}
     *
     * @return true if the response's headers has been computed by an {@link AsyncHandler}
     */
    boolean hasResponseHeaders();

    /**
     * Return true if the response's body has been computed by an {@link AsyncHandler}.
     * It will return false if:
     * <ul>
     *   <li>either the {@link AsyncHandler#onStatusReceived(HttpResponseStatus)} returned {@link AsyncHandler.State#ABORT}</li>
     *   <li>or {@link AsyncHandler#onHeadersReceived(HttpHeaders)} returned {@link AsyncHandler.State#ABORT}</li>
     *   <li>response body was empty</li>
     * </ul>
     *
     * @return true if the response's body has been computed by an {@link AsyncHandler} to new empty bytes
     */
    boolean hasResponseBody();

    /**
     * Return the HTTP protocol version used for this response.
     *
     * @return the protocol, defaults to {@link HttpProtocol#HTTP_1_1}
     */
    default HttpProtocol getProtocol() {
        return HttpProtocol.HTTP_1_1;
    }

    /**
     * Get the remote address that the client initiated the request to.
     *
     * @return The remote address that the client initiated the request to. May be {@code null} if asynchronous provider is unable to provide the remote address
     */
    SocketAddress getRemoteAddress();

    /**
     * Get the local address that the client initiated the request from.
     *
     * @return The local address that the client initiated the request from. May be {@code null} if asynchronous provider is unable to provide the local address
     */
    SocketAddress getLocalAddress();

    class ResponseBuilder {
        // Most responses carry no body part or one, so the first is held on its own and a list is filled only
        // once a second arrives; from then on the list holds every part, the first included.
        private @Nullable HttpResponseBodyPart firstBodyPart;
        private @Nullable List<HttpResponseBodyPart> bodyParts;
        private @Nullable HttpResponseStatus status;
        private @Nullable HttpHeaders headers;

        public void accumulate(HttpResponseStatus status) {
            this.status = status;
        }

        public void accumulate(HttpHeaders headers) {
            this.headers = this.headers == null ? headers : this.headers.add(headers);
        }

        /**
         * @param bodyPart a body part (possibly empty, but will be filtered out)
         */
        public void accumulate(HttpResponseBodyPart bodyPart) {
            if (bodyPart.length() > 0) {
                HttpResponseBodyPart first = firstBodyPart;
                if (first == null) {
                    firstBodyPart = bodyPart;
                } else {
                    List<HttpResponseBodyPart> parts = bodyParts;
                    if (parts == null) {
                        parts = bodyParts = new ArrayList<>(4);
                    }
                    if (parts.isEmpty()) {
                        parts.add(first);
                    }
                    parts.add(bodyPart);
                }
            }
        }

        /**
         * Build a {@link Response} instance
         *
         * @return a {@link Response} instance
         */
        public @Nullable Response build() {
            return status == null ? null : new NettyResponse(status, headers, bodyParts());
        }

        // A list of the response's own: reset() clears bodyParts, and a builder may build more than once, so a
        // response that held the builder's list would lose its body or take on the next response's.
        private List<HttpResponseBodyPart> bodyParts() {
            HttpResponseBodyPart first = firstBodyPart;
            if (first == null) {
                return Collections.emptyList();
            }
            List<HttpResponseBodyPart> parts = bodyParts;
            return parts == null || parts.isEmpty() ? Collections.singletonList(first) : new ArrayList<>(parts);
        }

        /**
         * Reset the internal state of this builder.
         */
        public void reset() {
            firstBodyPart = null;
            if (bodyParts != null) {
                bodyParts.clear();
            }
            status = null;
            headers = null;
        }
    }
}
