package org.sensepitch.edge;

import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.TooLongHttpHeaderException;
import io.netty.handler.codec.http.TooLongHttpLineException;
import io.netty.util.ReferenceCountUtil;

/// Answers a request head the HTTP codec could not decode, instead of passing it on to site
/// selection, where the empty head would be rejected as a missing host:
/// - 431 if the header is larger than the codec's limit (`TooLongHttpHeaderException`)
/// - 414 if the request line is longer than the codec's limit (`TooLongHttpLineException`)
/// - 400 for any other decoder failure, e.g. a malformed request line or header
///
/// Both size refusals are reported as [RequestOutcome#REQUEST_TOO_LARGE]; a 400 keeps the derived
/// outcome [RequestOutcome#COMPLETED] with the source [ResponseSource#EDGE], like other requests
/// the edge rejects itself. The
/// response has `Connection: close`, so [IngressTimeoutHandler] closes the connection after it:
/// the codec discards everything the client sends after a failure, so the connection cannot be
/// reused. The client may still be sending, so the close is in stages, see [LingeringClose].
///
/// A body the codec cannot decode, a malformed chunk size, a chunk not followed by CRLF or an
/// invalid trailer, ends the request too. The codec passes it on as an empty last content with the
/// failure and discards everything after it (`HttpObjectDecoder#invalidChunk` in Netty 4.2). That
/// content is dropped and released, so an upstream never sees the truncated body as complete. While
/// no final response has started the client gets a 400 with `Connection: close` and the connection
/// is closed when it is written; otherwise a second response would corrupt the stream, so the
/// connection is closed at once, as [DownstreamHandler#completeWithError] does. The outcome is the
/// one of the 400 for a head. With a [DownstreamHandler] in the pipeline the 400 is its
/// [DownstreamHandler#completeWithError]: the upstream, which already got the head and maybe a
/// part of the body, is dropped before the 400 is written, so a response it sends while the write
/// is pending, e.g. to a slow client, cannot follow the 400 on the wire.
///
/// Place it after [RequestLoggingHandler] and [IngressTimeoutHandler], so the request is logged
/// and counted and the timeouts see the response, and before every handler that looks at the
/// request. The limits are [ConnectionConfig#maxInitialLineLength()] and
/// [ConnectionConfig#maxHeaderSize()], see `doc/design/request-body-limit-draft.md`.
///
/// @author Jens Wilke
@ChannelHandler.Sharable
public class DecoderFailureHandler extends ChannelInboundHandlerAdapter {

  @Override
  public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
    if (msg instanceof HttpRequest request) {
      Throwable cause = request.decoderResult().cause();
      if (cause != null) {
        ReferenceCountUtil.release(request);
        reject(ctx, cause);
        return;
      }
    }
    if (msg instanceof HttpContent content && content.decoderResult().isFailure()) {
      ReferenceCountUtil.release(content);
      rejectBody(ctx);
      return;
    }
    super.channelRead(ctx, msg);
  }

  /// Ends the request whose body could not be decoded, see the class doc
  private static void rejectBody(ChannelHandlerContext ctx) {
    RequestLoggingHandler requestLog = RequestLoggingHandler.find(ctx);
    if (requestLog != null && requestLog.isResponseStarted()) {
      ctx.close();
      return;
    }
    ChannelHandlerContext exchange = ctx.pipeline().context(DownstreamHandler.class);
    if (exchange != null) {
      // drops the upstream before the 400 is written, so no upstream response can follow it
      ((DownstreamHandler) exchange.handler())
          .completeWithError(exchange, HttpResponseStatus.BAD_REQUEST);
      return;
    }
    ctx.writeAndFlush(response(HttpResponseStatus.BAD_REQUEST)).addListener(LingeringClose.CLOSE);
  }

  /// Sends the status for the decoder failure `cause`, the connection is closed after it
  private static void reject(ChannelHandlerContext ctx, Throwable cause) {
    HttpResponseStatus status = statusFor(cause);
    if (status != HttpResponseStatus.BAD_REQUEST) {
      RequestLoggingHandler.reportOutcome(ctx, RequestOutcome.REQUEST_TOO_LARGE);
    }
    ctx.writeAndFlush(response(status));
  }

  /// A response without content and with `Connection: close`
  private static FullHttpResponse response(HttpResponseStatus status) {
    FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status);
    response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
    return response;
  }

  /// The response status for a decoder failure, see the class doc
  private static HttpResponseStatus statusFor(Throwable cause) {
    if (cause instanceof TooLongHttpHeaderException) {
      return HttpResponseStatus.REQUEST_HEADER_FIELDS_TOO_LARGE;
    }
    if (cause instanceof TooLongHttpLineException) {
      return HttpResponseStatus.REQUEST_URI_TOO_LONG;
    }
    return HttpResponseStatus.BAD_REQUEST;
  }
}
