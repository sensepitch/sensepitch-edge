package org.sensepitch.edge;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.handler.codec.quic.QuicStreamChannel;
import io.netty.handler.ssl.SniCompletionEvent;
import io.netty.handler.ssl.SniHandler;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.ssl.SslHandshakeCompletionEvent;
import javax.net.ssl.SSLSession;

/// Holds the negotiated TLS parameters of a connection for the handlers behind it, the request
/// log. The TLS listener places it right after the [SniHandler]; [Proxy#addHttpHandlers] refuses a
/// pipeline without it, see [#requireTls(ChannelPipeline)]. Tests of the request pipeline on an
/// `EmbeddedChannel`, which has no TLS, put a stand-in of their own at its place.
///
/// On the QUIC listener it is the first handler of each request stream, see [QuicListener]. The
/// handshake completed on the QUIC connection before the stream existed, so when the stream
/// becomes active it takes the session from the connection and replays the connection's TLS
/// events into the stream: the [SniCompletionEvent] and a successful
/// [SslHandshakeCompletionEvent]. The handlers behind it, e.g. [IngressTimeoutHandler] and
/// [SanitizeHostHandler], then see a stream like a TLS connection.
///
/// One instance per connection or request stream.
///
/// @author Jens Wilke
class TlsSessionHandler extends ChannelInboundHandlerAdapter {

  private String protocol;
  private String cipher;

  /// Checks that the pipeline encrypts, called by [Proxy#addHttpHandlers] when the channel is set
  /// up. Not done in `handlerAdded`: Netty does not throw an exception of `handlerAdded` to the
  /// caller, it removes the handler and fires `exceptionCaught`.
  ///
  /// @throws IllegalStateException if the pipeline has neither an [SniHandler] nor an
  ///   [SslHandler], and is no QUIC stream; the `SniHandler` replaces itself by the `SslHandler`
  ///   after the ClientHello, QUIC always runs TLS 1.3
  void requireTls(ChannelPipeline pipeline) {
    if (!(pipeline.channel() instanceof QuicStreamChannel)
        && pipeline.get(SniHandler.class) == null
        && pipeline.get(SslHandler.class) == null) {
      throw new IllegalStateException("No TLS in front of the request pipeline");
    }
  }

  /// Takes the parameters when the handshake succeeded; the `SslHandler` that fired the event is
  /// in the pipeline at that moment
  @Override
  public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
    if (evt instanceof SslHandshakeCompletionEvent completion && completion.isSuccess()) {
      take(ctx.pipeline().get(SslHandler.class).engine().getSession());
    }
    super.userEventTriggered(ctx, evt);
  }

  /// On a QUIC stream: takes the session of the connection and replays its TLS events behind this
  /// handler, after the stream became active, as on a TLS connection, see the class doc
  @Override
  public void channelActive(ChannelHandlerContext ctx) throws Exception {
    super.channelActive(ctx);
    if (ctx.channel() instanceof QuicStreamChannel stream) {
      take(stream.parent().sslEngine().getSession());
      SniCompletionEvent sni = QuicConnectionHandler.of(stream.parent()).sni();
      if (sni != null) {
        ctx.fireUserEventTriggered(sni);
      }
      ctx.fireUserEventTriggered(SslHandshakeCompletionEvent.SUCCESS);
    }
  }

  private void take(SSLSession session) {
    protocol = session.getProtocol();
    cipher = session.getCipherSuite();
  }

  /// Negotiated protocol as reported by the JDK, e.g. `TLSv1.3`; set before the first request is
  /// decoded, the handshake comes first
  String protocol() {
    return protocol;
  }

  /// Negotiated cipher suite, IANA name, e.g. `TLS_AES_128_GCM_SHA256`
  String cipher() {
    return cipher;
  }
}
