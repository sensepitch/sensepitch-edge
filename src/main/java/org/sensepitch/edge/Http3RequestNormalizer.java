package org.sensepitch.edge;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http3.HttpConversionUtil;

/// Presents an HTTP request of Netty's `Http3FrameToHttpObjectCodec` like one of the TCP listener's
/// `HttpServerCodec`, so the request pipeline and the upstream see the same request on both
/// transports. Placed right behind the codec on every request stream, see [Proxy].
///
/// - The codec adds `Transfer-Encoding: chunked` to every request without `Content-Length`, since
///   over HTTP/3 the end of the stream ends the body; a GET would look like a request with a body
///   and be refused. The head is held until the first part of the body or the end of the stream
///   arrives: when the stream ends without a body, the marker is removed, as the TCP codec presents
///   such a request. A client that sends the head without ending the stream is bounded by the
///   receive timeout, as a slow head on TCP.
/// - The codec adds its extension headers, e.g. `x-http3-stream-id` and `x-http3-scheme`, which
///   are internal to Netty; they are removed, so they never reach the upstream.
///
/// One instance per request stream.
///
/// @author Jens Wilke
final class Http3RequestNormalizer extends ChannelInboundHandlerAdapter {

  /// The head while it is not known whether a body follows
  private HttpRequest held;

  @Override
  public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
    if (msg instanceof HttpRequest request) {
      HttpHeaders headers = request.headers();
      for (HttpConversionUtil.ExtensionHeaderNames name :
          HttpConversionUtil.ExtensionHeaderNames.values()) {
        headers.remove(name.text());
      }
      if (!HttpUtil.isContentLengthSet(request)) {
        held = request;
        return;
      }
    } else if (held != null) {
      HttpRequest head = held;
      held = null;
      if (msg instanceof LastHttpContent last
          && !last.content().isReadable()
          && last.trailingHeaders().isEmpty()) {
        head.headers().remove(HttpHeaderNames.TRANSFER_ENCODING);
      }
      ctx.fireChannelRead(head);
    }
    super.channelRead(ctx, msg);
  }
}
