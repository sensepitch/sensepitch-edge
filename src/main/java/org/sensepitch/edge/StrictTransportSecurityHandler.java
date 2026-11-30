package org.sensepitch.edge;

import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.util.AsciiString;

/// Adds the default `Strict-Transport-Security` policy to every response of the request pipeline
/// that has none, see "HSTS always, not configurable" in `doc/design/encrypted-transport.md`. It
/// is the first handler [Proxy#addHttpHandlers] adds, so every response written further down
/// passes it: forwarded ones, configured static ones, and the ones the edge generates itself, e.g.
/// the protection challenge, a fallback page, an error page, an unserviced host's redirect or a
/// timeout. A policy of the upstream or of a static response is kept, also `max-age=0`.
/// [DownstreamHandler] removes the hop-by-hop headers of a forwarded response before it reaches
/// this handler, so a policy the upstream named in `Connection` is replaced by the default.
///
/// The plain HTTP listener has no such handler: RFC 6797, section 7.2 forbids the header over
/// plain HTTP.
///
/// @author Jens Wilke
@ChannelHandler.Sharable
public class StrictTransportSecurityHandler extends ChannelOutboundHandlerAdapter {

  static final AsciiString STRICT_TRANSPORT_SECURITY =
      AsciiString.cached("Strict-Transport-Security");

  /// One year, without `includeSubDomains` and `preload`, see the design document
  static final String DEFAULT_POLICY = "max-age=31536000";

  @Override
  public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise)
      throws Exception {
    if (msg instanceof HttpResponse response) {
      HttpHeaders headers = response.headers();
      if (!headers.contains(STRICT_TRANSPORT_SECURITY)) {
        headers.set(STRICT_TRANSPORT_SECURITY, DEFAULT_POLICY);
      }
    }
    super.write(ctx, msg, promise);
  }
}
