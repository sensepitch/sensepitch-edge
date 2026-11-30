package org.sensepitch.edge;

import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/// The receive timeout of the plain HTTP listener: the head of the request must be complete within
/// [ConnectionConfig#receiveTimeoutSeconds()] from accept, also when the client sends no byte. A
/// late client gets a 408 with `Connection: close` and the connection is closed, counted in
/// [ProxyMetrics#ingressTimeoutCounter] with the phase [IngressTimeoutHandler#RECEIVE_HEAD].
///
/// The listener answers one request per connection, see [HttpToHttpsRedirectHandler], so one
/// timer from accept is enough: bytes received do not move it, the head or the close cancels it.
/// Place it after the HTTP codec, which encodes the 408.
///
/// @author Jens Wilke
public final class PlainHttpReceiveTimeoutHandler extends ChannelInboundHandlerAdapter {

  private final long timeoutSeconds;
  private final ProxyMetrics metrics;
  private ScheduledFuture<?> future;

  public PlainHttpReceiveTimeoutHandler(ConnectionConfig config, ProxyMetrics metrics) {
    this.timeoutSeconds = config.receiveTimeoutSeconds();
    this.metrics = metrics;
  }

  @Override
  public void channelActive(ChannelHandlerContext ctx) throws Exception {
    future = ctx.executor().schedule(() -> fire(ctx), timeoutSeconds, TimeUnit.SECONDS);
    super.channelActive(ctx);
  }

  @Override
  public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
    if (msg instanceof HttpRequest) {
      cancel();
    }
    super.channelRead(ctx, msg);
  }

  @Override
  public void channelInactive(ChannelHandlerContext ctx) throws Exception {
    cancel();
    super.channelInactive(ctx);
  }

  private void cancel() {
    if (future != null) {
      future.cancel(false);
      future = null;
    }
  }

  /// Answers 408 and closes, unless the connection was closed before `channelInactive` cancelled
  /// the timer, see [IngressTimeoutHandler]
  private void fire(ChannelHandlerContext ctx) {
    future = null;
    if (!ctx.channel().isOpen()) {
      return;
    }
    metrics.countTimeout(ctx, IngressTimeoutHandler.RECEIVE_HEAD);
    FullHttpResponse response =
        new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.REQUEST_TIMEOUT);
    response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
    ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
  }
}
