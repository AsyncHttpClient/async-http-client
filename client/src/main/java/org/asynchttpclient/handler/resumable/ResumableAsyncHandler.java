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
package org.asynchttpclient.handler.resumable;

import io.netty.handler.codec.http.HttpHeaders;
import org.asynchttpclient.AsyncHandler;
import org.asynchttpclient.DefaultRequest;
import org.asynchttpclient.HttpResponseBodyPart;
import org.asynchttpclient.HttpResponseStatus;
import org.asynchttpclient.Request;
import org.asynchttpclient.RequestBuilderBase;
import org.asynchttpclient.Response;
import org.asynchttpclient.Response.ResponseBuilder;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

import static io.netty.handler.codec.http.HttpHeaderNames.CONTENT_LENGTH;
import static io.netty.handler.codec.http.HttpHeaderNames.RANGE;

/**
 * An {@link AsyncHandler} which support resumable download, e.g. when used with an {@link ResumableIOExceptionFilter},
 * this handler can resume the download operation at the point it was before the interruption occurred. This prevents having to
 * download the entire file again. It's the responsibility of the {@link ResumableAsyncHandler}
 * to track how many bytes has been transferred and to properly adjust the file's write position.
 * <br>
 * In case of a JVM crash/shutdown, you can create an instance of this class and pass the last valid bytes position.
 * <p>
 * Use one handler per download. Executing it again after a failure continues that download.
 * <p>
 * Beware that it registers a shutdown hook, that will cause a ClassLoader leak when used in an appserver and only redeploying the application.
 */
public class ResumableAsyncHandler implements AsyncHandler<Response>, RequestRangeAdjuster {
    private static final Logger LOGGER = LoggerFactory.getLogger(ResumableAsyncHandler.class);
    private static final ResumableIndexThread resumeIndexThread = new ResumableIndexThread();
    private static Map<String, Long> resumableIndex = Collections.emptyMap();

    private final long initialOffset;
    private boolean initialOffsetGiven;
    private final AtomicLong byteTransferred;
    private final ResumableProcessor resumableProcessor;
    private final Map<String, Long> index;
    private final @Nullable AsyncHandler<Response> decoratedAsyncHandler;
    private final boolean accumulateBody;
    private String url = "";
    // The offset this handler asked for last.
    private long requestedOffset;
    // The position of the next body part of the current response.
    private long responseOffset;
    // Whether a body started and did not end, so that the next request has to continue it.
    private boolean partial;
    private final ResponseBuilder responseBuilder = new ResponseBuilder();
    private ResumableListener resumableListener = new NULLResumableListener();

    private ResumableAsyncHandler(long byteTransferred, @Nullable ResumableProcessor resumableProcessor,
                                  @Nullable AsyncHandler<Response> decoratedAsyncHandler, boolean accumulateBody) {

        initialOffset = byteTransferred;
        requestedOffset = byteTransferred;
        this.byteTransferred = new AtomicLong(byteTransferred);

        if (resumableProcessor == null) {
            resumableProcessor = new NULLResumableHandler();
        }
        this.resumableProcessor = resumableProcessor;

        index = resumableProcessor.load();
        resumableIndex = index;
        resumeIndexThread.addResumableProcessor(resumableProcessor);

        this.decoratedAsyncHandler = decoratedAsyncHandler;
        this.accumulateBody = accumulateBody;
    }

    public ResumableAsyncHandler(long byteTransferred) {
        this(byteTransferred, null, null, false);
    }

    public ResumableAsyncHandler(boolean accumulateBody) {
        this(0, null, null, accumulateBody);
    }

    public ResumableAsyncHandler() {
        this(0, null, null, false);
    }

    public ResumableAsyncHandler(AsyncHandler<Response> decoratedAsyncHandler) {
        this(0, new PropertiesBasedResumableProcessor(), decoratedAsyncHandler, false);
    }

    public ResumableAsyncHandler(long byteTransferred, AsyncHandler<Response> decoratedAsyncHandler) {
        this(byteTransferred, new PropertiesBasedResumableProcessor(), decoratedAsyncHandler, false);
        initialOffsetGiven = true;
    }

    public ResumableAsyncHandler(ResumableProcessor resumableProcessor) {
        this(0, resumableProcessor, null, false);
    }

    public ResumableAsyncHandler(ResumableProcessor resumableProcessor, boolean accumulateBody) {
        this(0, resumableProcessor, null, accumulateBody);
    }

    @Override
    public State onStatusReceived(final HttpResponseStatus status) throws Exception {
        responseBuilder.accumulate(status);
        if (status.getStatusCode() == 200 || status.getStatusCode() == 206) {
            url = status.getUri().toUrl();
            // A 200 ignores the range.
            responseOffset = status.getStatusCode() == 200 ? 0 : requestedOffset;
        } else {
            if (status.getStatusCode() == 416) {
                // The saved offset would fail every later download as well.
                resumableProcessor.remove(status.getUri().toUrl());
            }
            return AsyncHandler.State.ABORT;
        }

        if (decoratedAsyncHandler != null) {
            return decoratedAsyncHandler.onStatusReceived(status);
        }

        return AsyncHandler.State.CONTINUE;
    }

    @Override
    public void onThrowable(Throwable t) {
        if (decoratedAsyncHandler != null) {
            decoratedAsyncHandler.onThrowable(t);
        } else {
            LOGGER.debug("", t);
        }
    }

    @Override
    public State onBodyPartReceived(HttpResponseBodyPart bodyPart) throws Exception {

        if (accumulateBody) {
            responseBuilder.accumulate(bodyPart);
        }

        State state = State.CONTINUE;
        try {
            resumableListener.onBytesReceived(bodyPart.getBodyByteBuffer());
        } catch (IOException ex) {
            return AsyncHandler.State.ABORT;
        }
        responseOffset += bodyPart.getBodyPartBytes().length;
        byteTransferred.set(responseOffset);
        partial = true;

        if (decoratedAsyncHandler != null) {
            state = decoratedAsyncHandler.onBodyPartReceived(bodyPart);
        }

        resumableProcessor.put(url, byteTransferred.get());
        if (bodyPart.isLast() && state == State.CONTINUE) {
            // A handler used again starts another download.
            partial = false;
            byteTransferred.set(requestedOffset);
        }

        return state;
    }

    @Override
    public @Nullable Response onCompleted() throws Exception {
        resumableProcessor.remove(url);
        resumableListener.onAllBytesReceived();

        if (decoratedAsyncHandler != null) {
            decoratedAsyncHandler.onCompleted();
        }
        // Not sure
        return responseBuilder.build();
    }

    @Override
    public State onHeadersReceived(HttpHeaders headers) throws Exception {
        responseBuilder.accumulate(headers);
        String contentLengthHeader = headers.get(CONTENT_LENGTH);
        if (contentLengthHeader != null) {
            if (Long.parseLong(contentLengthHeader) == -1L) {
                return AsyncHandler.State.ABORT;
            }
        }

        if (decoratedAsyncHandler != null) {
            return decoratedAsyncHandler.onHeadersReceived(headers);
        }
        return State.CONTINUE;
    }

    @Override
    public State onTrailingHeadersReceived(HttpHeaders headers) {
        responseBuilder.accumulate(headers);
        return State.CONTINUE;
    }

    /**
     * Invoke this API if you want to set the Range header on your {@link Request} based on the last valid bytes
     * position, or on {@link Request#getRangeOffset()} if the request has one and no bytes were received yet.
     *
     * @param request {@link Request}
     * @return a {@link Request} with the Range header properly set, or {@code request} itself when it needs no Range
     * header (it has one that this handler did not set, or no bytes were transferred yet) and has the charset and lists
     * that a built request has.
     */
    @Override
    public Request adjustRequestRange(Request request) {
        String range = request.getHeaders().get(RANGE);
        boolean ownRange = range != null && range.equals("bytes=" + requestedOffset + '-');
        if (!ownRange && (!partial || request.getRangeOffset() != 0)) {
            byteTransferred.set(startOffset(request));
        }

        long offset = byteTransferred.get();
        requestedOffset = offset;
        responseOffset = offset;
        boolean addRange = offset != 0 && (range == null || ownRange);
        // A DefaultRequest from the public constructor may carry null where build() sets a charset and lists.
        if (!addRange && request.getCharset() != null && request.getCookies() != null && request.getFormParams() != null
                && request.getBodyParts() != null) {
            return request;
        }
        // Exact class only: a subclass or another Request implementation may override what toBuilder() copies.
        RequestBuilderBase<?> builder = request.getClass() == DefaultRequest.class
                ? new PrototypeRequestBuilder(request) : request.toBuilder();
        if (addRange) {
            builder.setHeader(RANGE, "bytes=" + offset + '-');
        }
        return builder.build();
    }

    private long startOffset(Request request) {
        if (request.getRangeOffset() != 0) {
            return request.getRangeOffset();
        }
        long length = resumableListener == null ? 0 : resumableListener.length();
        if (length > 0) {
            return length;
        }
        // A listener that is set, or a body to accumulate, holds none of the bytes that the index knows of.
        if (!initialOffsetGiven && !accumulateBody && resumableListener instanceof NULLResumableListener) {
            Long saved = index.get(request.getUrl());
            if (saved != null) {
                return saved;
            }
        }
        return initialOffset;
    }

    /**
     * Set a {@link ResumableListener}. A download starts at its {@link ResumableListener#length()}; if that is 0, an
     * offset saved by a {@link ResumableProcessor} is not used.
     *
     * @param resumableListener a {@link ResumableListener}
     * @return this
     */
    public ResumableAsyncHandler setResumableListener(ResumableListener resumableListener) {
        this.resumableListener = resumableListener;
        return this;
    }

    /**
     * An interface to implement in order to manage the way the incomplete file management are handled.
     */
    public interface ResumableProcessor {

        /**
         * Associate a key with the number of bytes successfully transferred.
         *
         * @param key              a key. The recommended way is to use an url.
         * @param transferredBytes The number of bytes successfully transferred.
         */
        void put(String key, long transferredBytes);

        /**
         * Remove the key associate value.
         *
         * @param key key from which the value will be discarded
         */
        void remove(String key);

        /**
         * Save the current {@link Map} instance which contains information about the current transfer state.
         * This method *only* invoked when the JVM is shutting down.
         *
         * @param map the current transfer state
         */
        void save(Map<String, Long> map);

        /**
         * Load the {@link Map} in memory, contains information about the transferred bytes.
         *
         * @return {@link Map} current transfer state
         */
        Map<String, Long> load();
    }

    private static class ResumableIndexThread extends Thread {

        public final ConcurrentLinkedQueue<ResumableProcessor> resumableProcessors = new ConcurrentLinkedQueue<>();

        private ResumableIndexThread() {
            Runtime.getRuntime().addShutdownHook(this);
        }

        public void addResumableProcessor(ResumableProcessor p) {
            resumableProcessors.offer(p);
        }

        @Override
        public void run() {
            for (ResumableProcessor p : resumableProcessors) {
                p.save(resumableIndex);
            }
        }
    }

    private static class NULLResumableHandler implements ResumableProcessor {

        @Override
        public void put(String url, long transferredBytes) {
        }

        @Override
        public void remove(String uri) {
        }

        @Override
        public void save(Map<String, Long> map) {
        }

        @Override
        public Map<String, Long> load() {
            return new HashMap<>();
        }
    }

    /**
     * Copies a request as {@link Request#toBuilder()} does, but keeps its URI as it is: {@code toBuilder()} encodes
     * the URI again, which changes one built with URL encoding disabled.
     * The package-private {@code RequestBuilder} constructor that does the same is not visible from this package.
     */
    private static final class PrototypeRequestBuilder extends RequestBuilderBase<PrototypeRequestBuilder> {

        private PrototypeRequestBuilder(Request prototype) {
            super(prototype, true, false);
        }
    }

    private static class NULLResumableListener implements ResumableListener {

        @Override
        public void onBytesReceived(ByteBuffer byteBuffer) {
        }

        @Override
        public void onAllBytesReceived() {
        }

        @Override
        public long length() {
            return 0;
        }
    }
}
