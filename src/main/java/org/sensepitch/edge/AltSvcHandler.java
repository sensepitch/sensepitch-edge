package org.sensepitch.edge;

import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.util.AsciiString;

/// Announces the HTTP/3 listener with an `Alt-Svc` header (RFC 7838, RFC 9114 section 3.1.1) on
/// every response of the TLS listener, when QUIC is enabled: browsers try HTTP/3 only when it is
/// announced. Placed next to [StrictTransportSecurityHandler] by [Proxy#addHttpHandlers], so the
/// responses the edge writes itself carry it too: a client whose first response is an admission
/// page learns it as well. A value of the upstream is replaced, the edge is the endpoint the
/// client talks to. Not on QUIC streams, the client found the listener already.
///
/// @author Jens Wilke
@ChannelHandler.Sharable
final class AltSvcHandler extends ChannelOutboundHandlerAdapter {

  static final AsciiString ALT_SVC = AsciiString.cached("Alt-Svc");

  /// The freshness of the announcement, one day, as in NGINX's example; see
  /// `doc/design/quic-http3.md`
  static final int MAX_AGE_SECONDS = 86400;

  private final String value;

  /// @param advertisedPort the UDP port the clients reach, [QuicConfig#advertisedPort()]
  AltSvcHandler(int advertisedPort) {
    value = "h3=\":" + advertisedPort + "\"; ma=" + MAX_AGE_SECONDS;
  }

  @Override
  public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise)
      throws Exception {
    if (msg instanceof HttpResponse response) {
      response.headers().set(ALT_SVC, value);
    }
    super.write(ctx, msg, promise);
  }
}
