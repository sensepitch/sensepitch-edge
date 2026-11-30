package org.sensepitch.edge;

import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.ReferenceCountUtil;
import java.util.Set;

/// Refuses a `GET`, `HEAD` or `DELETE` request whose head announces a body, chunked or with a
/// `Content-Length` above 0, the rule of [IngressTimeoutHandler#hasBody]. `Content-Length: 0` is
/// no body and passes. RFC 9110, sections 9.3.1, 9.3.2 and 9.3.5: such content "has no generally
/// defined semantics, cannot alter the meaning or target of the request", it names its "potential
/// as a request smuggling attack", and "A client SHOULD NOT generate content" in these requests
/// "unless it is made directly to an origin server"; the edge is not one.
///
/// The head is not passed on, so no site serves the request and no upstream is connected. The
/// client gets 400 with `Connection: close`, logged with the outcome [RequestOutcome#COMPLETED]
/// and the source [ResponseSource#EDGE], like other requests the edge rejects itself; the request
/// is malformed for the edge, not too large. The connection is closed once the 400 is written,
/// like the 413 of [RequestBodyLimitHandler].
///
/// A refusal is terminal for the connection: the handler replaces itself by one that drops and
/// releases every later message, the body of the refused request and any pipelined request alike,
/// until the close. The handler keeps no state, so it is shared and a connection that is never
/// refused costs nothing.
///
/// [Proxy#addHttpHandlers] adds it after the [DecoderFailureHandler], before every handler that
/// serves the request; [RequestLoggingHandler] and [IngressTimeoutHandler] in front of it log the
/// request and see the response.
///
/// @author Jens Wilke
@ChannelHandler.Sharable
public final class RequestBodyNotAllowedHandler extends ChannelInboundHandlerAdapter {

  /// The methods that must not carry a body
  static final Set<HttpMethod> METHODS_WITHOUT_BODY =
      Set.of(HttpMethod.GET, HttpMethod.HEAD, HttpMethod.DELETE);

  /// Drops and releases everything read after a refusal, see the class doc
  private static final ChannelHandler DROP_ALL = new DropAll();

  @Override
  public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
    if (msg instanceof HttpRequest request
        && METHODS_WITHOUT_BODY.contains(request.method())
        && IngressTimeoutHandler.hasBody(request)) {
      ReferenceCountUtil.release(request);
      refuse(ctx);
      return;
    }
    super.channelRead(ctx, msg);
  }

  /// Answers 400 and drops what follows, see the class doc
  private static void refuse(ChannelHandlerContext ctx) {
    // before the write: the codec may pass on more messages of this read, also after the close.
    // The context stays usable for the write, Netty links it to its replacement.
    ctx.pipeline().replace(ctx.name(), null, DROP_ALL);
    FullHttpResponse response =
        new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.BAD_REQUEST);
    response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
    ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
  }

  /// Takes the place of the handler after a refusal
  @ChannelHandler.Sharable
  private static final class DropAll extends ChannelInboundHandlerAdapter {
    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
      ReferenceCountUtil.release(msg);
    }
  }
}
