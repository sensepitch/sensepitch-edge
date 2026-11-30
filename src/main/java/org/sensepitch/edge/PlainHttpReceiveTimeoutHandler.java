package org.sensepitch.edge;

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
/// late client gets a 408 with `Connection: close` and the connection is closed in stages, see
/// [LingeringClose]. Counted in [ProxyMetrics#ingressTimeoutCounter] with the phase
/// [IngressTimeoutHandler#RECEIVE_HEAD] and
/// the ingress [SanitizeHostHandler#PLAIN_HTTP]; before 2026-11-30 the ingress was
/// [SanitizeHostHandler#NIL_HOST], which also counts TLS connections without a request.
///
/// The listener answers one request per connection, see [HttpToHttpsRedirectHandler], so one
/// timer from accept is enough: bytes received do not move it, the head or the close cancels it.
/// Place it after the HTTP codec, which encodes the 408.
///
/// On shutdown, see [TrackIngressConnectionsHandler#drain()], a connection whose head is not
/// complete yet is closed at once, without a 408 and not counted, like an idle connection of the
/// TLS listener, see [IngressTimeoutHandler]. A connection with a complete head is left to
/// [HttpToHttpsRedirectHandler], which closes it after the redirect.
///
/// @author Jens Wilke
public final class PlainHttpReceiveTimeoutHandler extends ChannelInboundHandlerAdapter {

  private final long timeoutSeconds;
  private final ProxyMetrics metrics;
  private final LingeringClose.Settings linger;
  private ScheduledFuture<?> future;

  /// A complete request head was received, the connection is no longer idle
  private boolean headReceived;

  public PlainHttpReceiveTimeoutHandler(ConnectionConfig config, ProxyMetrics metrics) {
    this.timeoutSeconds = config.receiveTimeoutSeconds();
    this.metrics = metrics;
    linger = LingeringClose.Settings.of(config, metrics);
  }

  @Override
  public void channelActive(ChannelHandlerContext ctx) throws Exception {
    future = ctx.executor().schedule(() -> fire(ctx), timeoutSeconds, TimeUnit.SECONDS);
    super.channelActive(ctx);
  }

  @Override
  public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
    if (msg instanceof HttpRequest) {
      headReceived = true;
      cancel();
    }
    super.channelRead(ctx, msg);
  }

  /// Closes a connection that has no complete head yet when the shutdown drain reaches it, see the
  /// class doc
  @Override
  public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
    if (evt != TrackIngressConnectionsHandler.ShutdownEvent.SHUTDOWN) {
      super.userEventTriggered(ctx, evt);
      return;
    }
    if (!headReceived) {
      cancel();
      ctx.close();
    }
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
    metrics.countTimeout(SanitizeHostHandler.PLAIN_HTTP, IngressTimeoutHandler.RECEIVE_HEAD);
    FullHttpResponse response =
        new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.REQUEST_TIMEOUT);
    response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
    // the head is not complete, the client may still be sending it
    LingeringClose.closeAfter(ctx.writeAndFlush(response), linger);
  }
}
