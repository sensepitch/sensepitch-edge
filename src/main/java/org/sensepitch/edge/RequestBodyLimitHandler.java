package org.sensepitch.edge;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.ReferenceCountUtil;

/// Refuses an HTTP request whose body is larger than [ConnectionConfig#maxRequestBodyBytes()]:
/// - a `Content-Length` above the limit: the head is not passed on, so no handler serves the
///   request and no upstream is connected; the client gets 413 with `Connection: close`
/// - a body that grows above the limit while it is received, i.e. a chunked one, since the codec
///   delivers no more than the `Content-Length`: the part that crosses the limit and the rest of
///   the body, its last content included, are dropped, so an upstream never sees a complete
///   request. While no final response has started the client gets 413 with `Connection: close`,
///   otherwise a second response would corrupt the stream and the connection is closed, as
///   [DownstreamHandler#completeWithError] does.
///
/// With a [DownstreamHandler] in the pipeline the 413 is its [DownstreamHandler#completeWithError]:
/// the upstream, which may already have the head and a part of the body, is dropped before the 413
/// is written, so a response it sends while the write is pending, e.g. to a slow client, cannot
/// follow the 413 on the wire. Without one, e.g. in a test pipeline, the 413 is written from here.
///
/// Both are reported as [RequestOutcome#REQUEST_TOO_LARGE]. The connection is closed after the
/// 413, as for the other errors that end an exchange: the client would otherwise go on sending a
/// body nobody wants. RFC 9110, section 15.5.14: "the server MAY close the connection". The body
/// may still be arriving, so [IngressTimeoutHandler] closes in stages, see [LingeringClose].
///
/// A refusal is terminal for the connection: until the close, which waits for the 413 to be
/// written, every later message is dropped and released, the rest of the refused body and any
/// pipelined request with its body alike. A pipelined request must not pass the limit while the
/// 413 is still being sent.
///
/// [Proxy#addHttpHandlers] adds it after the [DecoderFailureHandler] only when a limit is set, so
/// the default costs nothing. One instance per connection, it counts the body of the current
/// request.
///
/// @author Jens Wilke
public final class RequestBodyLimitHandler extends ChannelInboundHandlerAdapter {

  private final long maxRequestBodyBytes;

  /// Body bytes of the current request received so far
  private long bodyBytes;

  /// A request was refused, everything read on the connection from then on is dropped
  private boolean refused;

  /// @param maxRequestBodyBytes the limit, above 0
  public RequestBodyLimitHandler(long maxRequestBodyBytes) {
    this.maxRequestBodyBytes = maxRequestBodyBytes;
  }

  @Override
  public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
    if (refused) {
      ReferenceCountUtil.release(msg);
      return;
    }
    if (msg instanceof HttpRequest request) {
      bodyBytes = 0;
      if (HttpUtil.getContentLength(request, 0L) > maxRequestBodyBytes) {
        ReferenceCountUtil.release(request);
        refuse(ctx);
        return;
      }
    }
    if (msg instanceof HttpContent content) {
      bodyBytes += content.content().readableBytes();
      if (bodyBytes > maxRequestBodyBytes) {
        ReferenceCountUtil.release(msg);
        refuse(ctx);
        return;
      }
    }
    super.channelRead(ctx, msg);
  }

  /// Ends the current request because its body is too large, see the class doc
  private void refuse(ChannelHandlerContext ctx) {
    refused = true;
    RequestLoggingHandler.reportOutcome(ctx, RequestOutcome.REQUEST_TOO_LARGE);
    RequestLoggingHandler requestLog = RequestLoggingHandler.find(ctx);
    if (requestLog != null && requestLog.isResponseStarted()) {
      ctx.close();
      return;
    }
    ChannelHandlerContext exchange = ctx.pipeline().context(DownstreamHandler.class);
    if (exchange != null) {
      // drops the upstream before the 413 is written, so no upstream response can follow it
      ((DownstreamHandler) exchange.handler())
          .completeWithError(exchange, HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE);
      return;
    }
    FullHttpResponse response =
        new DefaultFullHttpResponse(
            HttpVersion.HTTP_1_1, HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE);
    response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
    ctx.writeAndFlush(response).addListener(LingeringClose.CLOSE);
  }
}
