package org.sensepitch.edge;

import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http3.Http3FrameToHttpObjectCodec;

/// Passes the exceptions of a request stream around Netty's `Http3FrameToHttpObjectCodec` to the
/// handlers behind it, so the [ExceptionHandler] of the request pipeline counts them like the
/// errors on TCP, see [ProxyMetrics.IngressErrorType#HTTP3]. The codec handles an `Http3Exception`
/// or a `QuicException` itself (Netty 4.2.21, `Http3RequestStreamInboundHandler.exceptionCaught`):
/// it logs an `Http3Exception` at `ERROR`, once per request a client can send, and drops both
/// uncounted. Netty's frame codec already ended the stream or the connection on the wire, e.g. with
/// `H3_EXCESSIVE_LOAD` for a header section above the limit. Placed right in front of the codec,
/// see [Proxy].
///
/// @author Jens Wilke
@ChannelHandler.Sharable
final class Http3ErrorForwarder extends ChannelInboundHandlerAdapter {

  @Override
  public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
    ctx.pipeline().context(Http3FrameToHttpObjectCodec.class).fireExceptionCaught(cause);
  }
}
