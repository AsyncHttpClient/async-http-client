/*
 *    Copyright (c) 2014-2024 AsyncHttpClient Project. All rights reserved.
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
import io.netty.channel.ChannelHandler.Sharable;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.DecoderException;
import io.netty.handler.codec.TooLongFrameException;
import io.netty.handler.codec.compression.DecompressionException;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocket08FrameDecoder;
import io.netty.handler.codec.http.websocketx.WebSocketCloseStatus;
import io.netty.handler.codec.http.websocketx.WebSocketDecoderConfig;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.ScheduledFuture;
import org.asynchttpclient.AsyncHandler.State;
import org.asynchttpclient.AsyncHttpClientConfig;
import org.asynchttpclient.HttpResponseStatus;
import org.asynchttpclient.netty.NettyResponseFuture;
import org.asynchttpclient.netty.NettyResponseStatus;
import org.asynchttpclient.netty.channel.ChannelManager;
import org.asynchttpclient.netty.channel.Channels;
import org.asynchttpclient.netty.request.NettyRequestSender;
import org.asynchttpclient.netty.ws.NettyWebSocket;
import org.asynchttpclient.ws.WebSocketUpgradeHandler;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

import static io.netty.handler.codec.http.HttpHeaderNames.CONNECTION;
import static io.netty.handler.codec.http.HttpHeaderNames.SEC_WEBSOCKET_ACCEPT;
import static io.netty.handler.codec.http.HttpHeaderNames.SEC_WEBSOCKET_KEY;
import static io.netty.handler.codec.http.HttpHeaderNames.UPGRADE;
import static io.netty.handler.codec.http.HttpResponseStatus.SWITCHING_PROTOCOLS;
import static org.asynchttpclient.netty.channel.ChannelManager.WS_DECODER_HANDLER;
import static org.asynchttpclient.netty.channel.ChannelManager.WS_FRAME_AGGREGATOR;
import static org.asynchttpclient.util.MiscUtils.getCause;
import static org.asynchttpclient.ws.WebSocketUtils.getAcceptKey;

@Sharable
public final class WebSocketHandler extends AsyncHttpClientHandler {

    // How long the server gets to close the connection after a 1009, before the client closes it itself.
    private static final long CLOSE_HANDSHAKE_TIMEOUT_SECONDS = 10;
    private static final AttributeKey<Boolean> CLOSING_WITH_MESSAGE_TOO_BIG = AttributeKey.valueOf("closingWithMessageTooBig");

    public WebSocketHandler(AsyncHttpClientConfig config, ChannelManager channelManager, NettyRequestSender requestSender) {
        super(config, channelManager, requestSender);
    }

    private static WebSocketUpgradeHandler getWebSocketUpgradeHandler(NettyResponseFuture<?> future) {
        return (WebSocketUpgradeHandler) future.getAsyncHandler();
    }

    private static NettyWebSocket getNettyWebSocket(NettyResponseFuture<?> future) throws Exception {
        return getWebSocketUpgradeHandler(future).onCompleted();
    }

    private void upgrade(Channel channel, NettyResponseFuture<?> future, WebSocketUpgradeHandler handler, HttpResponse response, HttpHeaders responseHeaders) throws Exception {
        boolean validStatus = response.status().equals(SWITCHING_PROTOCOLS);
        boolean validUpgrade = response.headers().get(UPGRADE) != null;
        String connection = response.headers().get(CONNECTION);
        boolean validConnection = HttpHeaderValues.UPGRADE.contentEqualsIgnoreCase(connection);
        final boolean headerOK = handler.onHeadersReceived(responseHeaders) == State.CONTINUE;
        if (!headerOK || !validStatus || !validUpgrade || !validConnection) {
            requestSender.abort(channel, future, new IOException("Invalid handshake response"));
            return;
        }

        String accept = response.headers().get(SEC_WEBSOCKET_ACCEPT);
        String key = getAcceptKey(future.getNettyRequest().getHttpRequest().headers().get(SEC_WEBSOCKET_KEY));
        if (accept == null || !accept.equals(key)) {
            requestSender.abort(channel, future, new IOException("Invalid challenge. Actual: " + accept + ". Expected: " + key));
            return;
        }

        // set back the future so the protocol gets notified of frames
        // removing the HttpClientCodec from the pipeline might trigger a read with a WebSocket message
        // if it comes in the same frame as the HTTP Upgrade response
        Channels.setAttribute(channel, future);

        final NettyWebSocket webSocket = new NettyWebSocket(channel, responseHeaders);
        handler.setWebSocket(webSocket);
        channelManager.upgradePipelineForWebSockets(channel.pipeline());
        if (future.isDone()) {
            // A message too big came along with the upgrade response and failed the upgrade.
            return;
        }

        // We don't need to synchronize as replacing the "ws-decoder" will
        // process using the same thread.
        try {
            handler.onOpen(webSocket);
        } catch (Exception ex) {
            logger.warn("onSuccess unexpected exception", ex);
        }
        future.done();
    }

    private void abort(Channel channel, NettyResponseFuture<?> future, WebSocketUpgradeHandler handler, HttpResponseStatus status) {
        try {
            handler.onThrowable(new IOException("Invalid Status code=" + status.getStatusCode() + " text=" + status.getStatusText()));
        } finally {
            finishUpdate(future, channel, true);
        }
    }

    @Override
    public void handleRead(Channel channel, NettyResponseFuture<?> future, Object e) throws Exception {

        if (e instanceof HttpResponse) {
            // Unlike HttpHandler, this check cannot guard the whole method: a successful upgrade completes
            // the future (see upgrade() below) and the channel then keeps serving frames, so isDone() is
            // true for all normal WebSocket traffic. It belongs on the upgrade response alone, where a 101
            // arriving just as a request timeout aborted the future would otherwise still run onOpen and
            // deliver the WebSocket lifecycle after onThrowable had already fired.
            if (future.isDone()) {
                channelManager.closeChannel(channel);
                return;
            }

            HttpResponse response = (HttpResponse) e;
            if (logger.isDebugEnabled()) {
                HttpRequest httpRequest = future.getNettyRequest().getHttpRequest();
                logger.debug("\n\nRequest {}\n\nResponse {}\n", HttpMessageFormatter.format(httpRequest), HttpMessageFormatter.format(response));
            }

            WebSocketUpgradeHandler handler = getWebSocketUpgradeHandler(future);
            HttpResponseStatus status = new NettyResponseStatus(future.getUri(), response, channel);
            HttpHeaders responseHeaders = response.headers();

            if (!interceptors.exitAfterIntercept(channel, future, handler, response, status, responseHeaders)) {
                if (handler.onStatusReceived(status) == State.CONTINUE) {
                    upgrade(channel, future, handler, response, responseHeaders);
                } else {
                    abort(channel, future, handler, status);
                }
            }

        } else if (e instanceof WebSocketFrame) {
            if (isClosingWithMessageTooBig(channel)) {
                if (e instanceof CloseWebSocketFrame) {
                    getNettyWebSocket(future).handleFrame((CloseWebSocketFrame) e);
                }
                return;
            }
            WebSocketFrame frame = (WebSocketFrame) e;
            NettyWebSocket webSocket = getNettyWebSocket(future);
            // retain because we might buffer the frame
            if (webSocket.isReady()) {
                webSocket.handleFrame(frame);
            } else {
                // WebSocket hasn't been opened yet, but upgrading the pipeline triggered a read and a frame was sent along the HTTP upgrade response
                // as we want to keep sequential order (but can't notify user of open before upgrading, so he doesn't try to send immediately), we have to buffer
                webSocket.bufferFrame(frame);
            }

        } else if (!(e instanceof LastHttpContent)) {
            // ignore, end of handshake response
            logger.error("Invalid message {}", e);
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable e) {
        // RFC 6455 section 7.4.1: 1009 for a message too big to process, whether the aggregator refused it or the
        // inflater did.
        Throwable cause = getCause(e);
        boolean tooBig = (cause instanceof TooLongFrameException && ctx.pipeline().get(WS_FRAME_AGGREGATOR) != null)
                || (cause instanceof DecompressionException && ctx.pipeline().get(WS_DECODER_HANDLER) != null);
        if (isClosingWithMessageTooBig(ctx.channel())) {
            // The listener already got onError for the 1009, and gets onClose once the connection is closed.
            logger.debug("Exception while closing with 1009 on channel {}", ctx.channel(), cause);
            // Closing on a bad frame would leave the server's input unread.
            if (!(cause instanceof DecoderException)) {
                Channels.silentlyCloseChannel(ctx.channel());
            }
            return;
        }
        if (tooBig) {
            closeWithMessageTooBig(ctx, e);
            return;
        }
        super.exceptionCaught(ctx, e);
    }

    private static boolean isClosingWithMessageTooBig(Channel channel) {
        return channel.hasAttr(CLOSING_WITH_MESSAGE_TOO_BIG);
    }

    /**
     * Sends the 1009 and leaves closing the connection to the server, as RFC 6455 section 7.1.1 asks of a client,
     * discarding what the server still sends until then except its close frame. Closing it here instead would leave
     * that input unread, so the connection would be reset, and the server could lose the close frame and report 1006.
     * The connection keeps its permit until it is closed.
     */
    private void closeWithMessageTooBig(ChannelHandlerContext ctx, Throwable e) {
        Channel channel = ctx.channel();
        channel.attr(CLOSING_WITH_MESSAGE_TOO_BIG).set(Boolean.TRUE);
        ctx.writeAndFlush(new CloseWebSocketFrame(WebSocketCloseStatus.MESSAGE_TOO_BIG));
        ScheduledFuture<?> forceClose = ctx.executor().schedule(() -> Channels.silentlyCloseChannel(channel),
                CLOSE_HANDSHAKE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        channel.closeFuture().addListener(f -> forceClose.cancel(false));
        notifyMessageTooBig(channel, e);

        // The current decoder would answer a bad frame behind the message with a second close frame and close the
        // connection. Replacing it hands the bytes it still holds to one that only throws.
        ctx.pipeline().replace(WS_DECODER_HANDLER, WS_DECODER_HANDLER, new WebSocket08FrameDecoder(
                WebSocketDecoderConfig.newBuilder()
                        .expectMaskedFrames(false)
                        .allowExtensions(config.isEnableWebSocketCompression())
                        .maxFramePayloadLength(config.getWebSocketMaxFrameSize())
                        .closeOnProtocolViolation(false)
                        .build()));
    }

    private void notifyMessageTooBig(Channel channel, Throwable e) {
        Object attribute = Channels.getAttribute(channel);
        if (!(attribute instanceof NettyResponseFuture<?>)) {
            return;
        }
        NettyResponseFuture<?> future = (NettyResponseFuture<?>) attribute;
        logger.warn("onError", e);
        try {
            NettyWebSocket webSocket = getNettyWebSocket(future);
            if (webSocket != null) {
                webSocket.markClosing();
            }
            if (!future.isDone()) {
                // The message came along with the upgrade response, before onOpen: the upgrade fails instead, and
                // upgrade() does not open the WebSocket. As for any upgrade that fails, the listeners get onError and
                // no onClose.
                future.abort(e);
                Channels.setDiscard(channel);
            } else if (webSocket != null) {
                webSocket.onError(e);
            }
        } catch (Throwable t) {
            logger.error("onError", t);
        }
    }

    @Override
    public void handleException(NettyResponseFuture<?> future, Throwable e) {
        logger.warn("onError", e);

        try {
            NettyWebSocket webSocket = getNettyWebSocket(future);
            if (webSocket != null) {
                webSocket.onError(e);
                webSocket.sendCloseFrame();
            }
        } catch (Throwable t) {
            logger.error("onError", t);
        }
    }

    @Override
    public void handleChannelInactive(NettyResponseFuture<?> future) {
        logger.trace("Connection was closed abnormally (that is, with no close frame being received).");

        try {
            NettyWebSocket webSocket = getNettyWebSocket(future);
            if (webSocket != null) {
                webSocket.onClose(1006, "Connection was closed abnormally (that is, with no close frame being received).");
            }
        } catch (Throwable t) {
            logger.error("onError", t);
        }
    }
}
