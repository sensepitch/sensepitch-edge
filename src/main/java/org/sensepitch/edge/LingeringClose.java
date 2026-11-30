package org.sensepitch.edge;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.socket.DuplexChannel;
import io.netty.handler.ssl.SslHandler;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/// Closes a client connection in stages after an answer to an incomplete HTTP request, one whose
/// head or body the client may still be sending. Closing a socket with unread received data makes
/// the TCP stack send a reset, which can erase the answer at the client before it was read, and
/// makes a client that is still sending fail its write (RFC 9112, section 9.6). Instead, when the
/// answer was written:
///
/// 1. With TLS a `close_notify` is sent, then the output of the connection is shut down: the
///    client reads the answer and the end of the stream.
/// 2. Reads are turned on and everything the client still sends is dropped, undecoded: the
///    handler is added first in the pipeline, in front of TLS and the HTTP codec.
/// 3. The connection is closed on the client's close (its FIN, which closes the channel, since
///    half-closure is not allowed), or when a bound is reached: nothing received for
///    [ConnectionConfig#lingerIdleSeconds()], [ConnectionConfig#lingerTotalSeconds()] from the
///    start, or more than [ConnectionConfig#lingerMaxBytes()] dropped.
///
/// A bound is counted in [ProxyMetrics#ingressTimeoutCounter] with the phase [#LINGER]; the
/// client's close is the normal end and is not counted. The answer itself is logged and counted
/// as before, lingering changes only how the socket ends. A read error while lingering, e.g. a
/// reset of the client, closes the connection and is not passed on.
///
/// Only a [DuplexChannel] can shut down its output; any other channel, e.g. the `EmbeddedChannel`
/// of a test, is closed at once, as is a channel whose answer write failed. So is every channel
/// when a linger bound is `0`, which switches the staged close off.
///
/// On shutdown, see [TrackIngressConnectionsHandler#drain()], a lingering connection is closed at
/// once and not counted: its answer was written, the drain does not wait for it. A connection
/// whose answer completes after the drain reached it is closed at once instead of lingering.
///
/// Callers: [IngressTimeoutHandler] for the TLS listener, which knows whether the request was
/// complete when the connection ends after a response, [PlainHttpReceiveTimeoutHandler] and
/// [HttpToHttpsRedirectHandler] for the plain HTTP listener. The handlers that write a closing
/// answer through [IngressTimeoutHandler] use [#CLOSE] instead of `ChannelFutureListener.CLOSE`,
/// so they do not cut the linger short. See `doc/design/lingering-close-draft.md` for the
/// research and the decisions.
///
/// @author Jens Wilke
public final class LingeringClose extends ChannelInboundHandlerAdapter {

  /// Phase value of [ProxyMetrics#ingressTimeoutCounter] for a linger that ended by a bound
  static final String LINGER = "linger";

  /// The bounds of a linger, from `listen.connection`, and the metrics that count them
  ///
  /// @param idleNanos the linger ends when the client sent nothing for this long
  /// @param totalNanos the linger ends at the latest this long after it started
  /// @param maxBytes the linger ends when more than this was dropped
  record Settings(ProxyMetrics metrics, long idleNanos, long totalNanos, long maxBytes) {

    static Settings of(ConnectionConfig config, ProxyMetrics metrics) {
      return new Settings(
          metrics,
          TimeUnit.SECONDS.toNanos(config.lingerIdleSeconds()),
          TimeUnit.SECONDS.toNanos(config.lingerTotalSeconds()),
          config.lingerMaxBytes());
    }

    /// A bound of `0` switches the staged close off, see [ConnectionConfig]
    boolean off() {
      return idleNanos == 0 || totalNanos == 0 || maxBytes == 0;
    }
  }

  /// Closes the channel of a completed write, unless it lingers. A handler that writes a closing
  /// answer in front of [IngressTimeoutHandler]'s decision uses it in place of
  /// `ChannelFutureListener.CLOSE`: the listener of [IngressTimeoutHandler] runs first and may
  /// have started the linger.
  static final ChannelFutureListener CLOSE =
      future -> {
        if (!isLingering(future.channel())) {
          future.channel().close();
        }
      };

  private final Settings settings;

  /// Start of the linger, for [Settings#totalNanos()]
  private long startNs;

  /// Time of the last read, for [Settings#idleNanos()]
  private long lastReadNs;

  /// Bytes dropped so far, for [Settings#maxBytes()]
  private long droppedBytes;

  private ScheduledFuture<?> timer;

  private LingeringClose(Settings settings) {
    this.settings = settings;
  }

  /// Closes the connection of the answer `written` in stages once the write completed, see the
  /// class doc. The answer is the last thing written on the connection.
  static void closeAfter(ChannelFuture written, Settings settings) {
    written.addListener(future -> start(written, settings));
  }

  /// Starts the linger of the connection of the completed answer write `written`, or closes the
  /// connection at once when it cannot linger, see the class doc. Nothing happens when the
  /// connection lingers already.
  static void start(ChannelFuture written, Settings settings) {
    Channel channel = written.channel();
    if (isLingering(channel)) {
      return;
    }
    if (!written.isSuccess()
        || !(channel instanceof DuplexChannel)
        || !channel.isActive()
        || settings.off()
        || TrackIngressConnectionsHandler.isDraining(channel)) {
      channel.close();
      return;
    }
    channel.pipeline().addFirst(new LingeringClose(settings));
  }

  /// The connection lingers, it is closed by the linger
  static boolean isLingering(Channel channel) {
    return channel.pipeline().get(LingeringClose.class) != null;
  }

  /// Shuts down the output, after a `close_notify` with TLS, and turns reads on
  @Override
  public void handlerAdded(ChannelHandlerContext ctx) {
    startNs = now(ctx);
    lastReadNs = startNs;
    schedule(ctx);
    SslHandler ssl = ctx.pipeline().get(SslHandler.class);
    ChannelFuture closeNotify = ssl != null ? ssl.closeOutbound() : ctx.newSucceededFuture();
    closeNotify.addListener(future -> ((DuplexChannel) ctx.channel()).shutdownOutput());
    // the edge may hold the reads, e.g. while connecting the upstream; enabling them reads
    ctx.channel().config().setAutoRead(true);
  }

  // inbound: everything the client sends is dropped

  @Override
  public void channelRead(ChannelHandlerContext ctx, Object msg) {
    if (msg instanceof ByteBuf bytes) {
      droppedBytes += bytes.readableBytes();
    }
    ReferenceCountUtil.release(msg);
    lastReadNs = now(ctx);
    // the reads of one batch may follow the close
    if (droppedBytes > settings.maxBytes() && ctx.channel().isOpen()) {
      end(ctx);
    }
  }

  /// Not passed on, the handlers behind see no more reads
  @Override
  public void channelReadComplete(ChannelHandlerContext ctx) {}

  /// A read error, e.g. the client's reset, ends the linger without a count
  @Override
  public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
    ctx.close();
  }

  /// On shutdown the connection is closed at once, not counted: its answer was written. The event
  /// is passed on first, the close removes the handlers behind.
  @Override
  public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
    super.userEventTriggered(ctx, evt);
    if (evt == TrackIngressConnectionsHandler.ShutdownEvent.SHUTDOWN) {
      ctx.close();
    }
  }

  @Override
  public void channelInactive(ChannelHandlerContext ctx) throws Exception {
    cancel();
    super.channelInactive(ctx);
  }

  // timer of the idle and the total bound, one scheduled future at a time

  /// Schedules the timer for the nearer of the idle and the total bound
  private void schedule(ChannelHandlerContext ctx) {
    timer = ctx.executor().schedule(() -> run(ctx), deadlineNs() - now(ctx), TimeUnit.NANOSECONDS);
  }

  /// Ends the linger when a bound is due, otherwise schedules the rest of the delay: a read only
  /// records its time, so a stream of reads costs no scheduling
  private void run(ChannelHandlerContext ctx) {
    timer = null;
    if (!ctx.channel().isOpen()) {
      // closed, channelInactive follows in a later task
      return;
    }
    if (deadlineNs() - now(ctx) > 0) {
      schedule(ctx);
      return;
    }
    end(ctx);
  }

  private long deadlineNs() {
    long idleNs = lastReadNs + settings.idleNanos();
    long totalNs = startNs + settings.totalNanos();
    return idleNs - totalNs < 0 ? idleNs : totalNs;
  }

  /// A bound was reached: counts it and closes
  private void end(ChannelHandlerContext ctx) {
    cancel();
    settings.metrics().countTimeout(ctx, LINGER);
    ctx.close();
  }

  private void cancel() {
    if (timer != null) {
      timer.cancel(false);
      timer = null;
    }
  }

  private static long now(ChannelHandlerContext ctx) {
    return ctx.executor().ticker().nanoTime();
  }
}
