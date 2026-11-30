package org.sensepitch.edge;

import static io.netty.util.concurrent.Ticker.newMockTicker;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.sensepitch.edge.LingeringClose.LINGER;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.concurrent.MockTicker;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/// The staged close of [LingeringClose] on a [HalfClosableEmbeddedChannel] with a simulated clock:
/// the output shutdown, the dropped reads, the client's close and the three bounds with their
/// count, with bounds other than the defaults, a bound of `0` and the shutdown. Its callers are
/// tested with their handlers, e.g. in [TimeoutsTest] and [PlainHttpReceiveTimeoutTest].
///
/// @author Jens Wilke
class LingeringCloseTest {

  static final int IDLE_SECONDS = 3;
  static final int TOTAL_SECONDS = 7;
  static final int MAX_BYTES = 1000;

  final MockTicker ticker = newMockTicker();
  final ProxyMetrics metrics = new ProxyMetrics();
  final LingeringClose.Settings settings = settings(IDLE_SECONDS, TOTAL_SECONDS, MAX_BYTES);
  final TrackIngressConnectionsHandler connections = new TrackIngressConnectionsHandler();

  /// What reached the handler behind the linger, which stands for TLS and the HTTP codec
  final List<Object> passedOn = new ArrayList<>();

  /// Exceptions that reached the handler behind the linger
  final List<Throwable> exceptions = new ArrayList<>();

  {
    // don't let the timer start at 0, which is never the case
    ticker.advance(123, SECONDS);
  }

  final HalfClosableEmbeddedChannel channel =
      new HalfClosableEmbeddedChannel(
          EmbeddedChannel.builder()
              .ticker(ticker)
              .handlers(
                  connections,
                  new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                      passedOn.add(msg);
                    }

                    @Override
                    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                      exceptions.add(cause);
                    }
                  }));

  @AfterEach
  void tearDown() {
    channel.finishAndReleaseAll();
  }

  /// After the answer was written the output is shut down and the connection stays open, reads
  /// are on and what the client sends is released, not passed on
  @Test
  void answerShutsDownOutputAndDropsWhatFollows() {
    channel.config().setAutoRead(false);
    ChannelFuture answer = answer();
    assertThat(channel.isOutputShutdown()).isFalse();
    LingeringClose.closeAfter(answer, settings);
    ByteBuf written = channel.readOutbound();
    assertThat(written.toString(StandardCharsets.US_ASCII)).isEqualTo("answer");
    written.release();
    assertThat(channel.isOutputShutdown()).isTrue();
    assertThat(channel.isActive()).isTrue();
    assertThat(LingeringClose.isLingering(channel)).isTrue();
    assertThat(channel.config().isAutoRead()).isTrue();
    ByteBuf rest = bytes(100);
    channel.writeInbound(rest);
    assertThat(rest.refCnt()).isZero();
    assertThat(passedOn).isEmpty();
    assertThat(channel.isActive()).isTrue();
  }

  /// The client's close is the normal end: not counted, and the timer is cancelled
  @Test
  void clientCloseIsNotCounted() {
    linger();
    channel.writeInbound(bytes(10));
    channel.close();
    assertThat(channel.runScheduledPendingTasks()).as("no timer left").isEqualTo(-1);
    assertThat(lingerBounds()).isZero();
  }

  /// A bound due after the close, before `channelInactive` cancelled the timer, is not counted:
  /// Netty fires `channelInactive` in a later task than the close. The close future listener runs
  /// in that window, there the time passes the bound and the due timer runs.
  @Test
  void boundDueAfterTheCloseIsNotCounted() {
    linger();
    AtomicLong nextScheduledInWindow = new AtomicLong();
    channel
        .closeFuture()
        .addListener(
            future -> {
              ticker.advance(IDLE_SECONDS, SECONDS);
              nextScheduledInWindow.set(channel.runScheduledPendingTasks());
            });
    channel.close();
    // the due timer ran in the window and did not reschedule itself
    assertThat(nextScheduledInWindow).hasValue(-1);
    assertThat(lingerBounds()).isZero();
  }

  /// Nothing received for the idle bound closes, counted; every read moves the idle bound
  @Test
  void idleBoundCloses() {
    linger();
    ticker.advance(IDLE_SECONDS - 1, SECONDS);
    channel.runPendingTasks();
    channel.writeInbound(bytes(1));
    ticker.advance(SECONDS.toMillis(IDLE_SECONDS) - 1, MILLISECONDS);
    channel.runPendingTasks();
    assertThat(channel.isActive()).as("the read moved the idle bound").isTrue();
    ticker.advance(1, MILLISECONDS);
    channel.runPendingTasks();
    assertThat(channel.isActive()).isFalse();
    assertThat(lingerBounds()).isEqualTo(1);
  }

  /// A client that keeps sending small parts is closed at the total bound, counted once
  @Test
  void totalBoundCloses() {
    linger();
    for (int i = 1; i < TOTAL_SECONDS; i++) {
      ticker.advance(1, SECONDS);
      channel.runPendingTasks();
      channel.writeInbound(bytes(1));
    }
    assertThat(channel.isActive()).isTrue();
    ticker.advance(1, SECONDS);
    channel.runPendingTasks();
    assertThat(channel.isActive()).isFalse();
    assertThat(lingerBounds()).isEqualTo(1);
  }

  /// Up to the byte bound the connection stays, more closes, counted once also when more reads
  /// of the same batch follow the close
  @Test
  void byteBoundCloses() {
    linger();
    channel.writeInbound(bytes(MAX_BYTES - 1));
    channel.writeInbound(bytes(1));
    assertThat(channel.isActive()).isTrue();
    ByteBuf following = bytes(1);
    channel.writeInbound(bytes(1), following);
    assertThat(channel.isActive()).isFalse();
    assertThat(following.refCnt()).isZero();
    assertThat(lingerBounds()).isEqualTo(1);
    assertThat(passedOn).isEmpty();
  }

  /// A read error, e.g. the client's reset, closes without a count and is not passed on
  @Test
  void readErrorCloses() {
    linger();
    channel.pipeline().fireExceptionCaught(new IOException("Connection reset by peer"));
    assertThat(channel.isActive()).isFalse();
    assertThat(exceptions).isEmpty();
    assertThat(lingerBounds()).isZero();
  }

  /// An answer whose write failed is followed by a close at once
  @Test
  void failedAnswerClosesAtOnce() {
    LingeringClose.closeAfter(channel.newFailedFuture(new IOException("broken pipe")), settings);
    assertThat(channel.isActive()).isFalse();
    assertThat(channel.isOutputShutdown()).isFalse();
  }

  /// A connection the client closed before the answer write completed does not linger
  @Test
  void closedChannelDoesNotLinger() {
    ChannelFuture answer = answer();
    channel.close();
    LingeringClose.start(answer, settings);
    assertThat(LingeringClose.isLingering(channel)).isFalse();
    assertThat(channel.isOutputShutdown()).isFalse();
  }

  /// A channel that cannot shut down its output is closed at once
  @Test
  void channelWithoutHalfCloseClosesAtOnce() {
    EmbeddedChannel plain = new EmbeddedChannel();
    LingeringClose.closeAfter(plain.writeAndFlush(bytes(1)), settings);
    assertThat(plain.isActive()).isFalse();
    plain.finishAndReleaseAll();
  }

  /// [LingeringClose#CLOSE] leaves a lingering connection open and closes any other; a second
  /// start keeps the one linger
  @Test
  void closeListenerLeavesTheLinger() {
    linger();
    ChannelFuture second = channel.newSucceededFuture();
    LingeringClose.start(second, settings);
    assertThat(
            channel.pipeline().names().stream()
                .filter(n -> n.startsWith(LingeringClose.class.getSimpleName() + "#")))
        .hasSize(1);
    second.addListener(LingeringClose.CLOSE);
    assertThat(channel.isActive()).isTrue();
    EmbeddedChannel other = new EmbeddedChannel();
    other.newSucceededFuture().addListener(LingeringClose.CLOSE);
    assertThat(other.isActive()).isFalse();
  }

  /// The bounds come from [ConnectionConfig], the defaults are the decided ones
  @Test
  void defaultsAreTheDecidedBounds() {
    LingeringClose.Settings defaults =
        LingeringClose.Settings.of(ConnectionConfig.DEFAULT, metrics);
    assertThat(defaults.idleNanos()).isEqualTo(SECONDS.toNanos(2));
    assertThat(defaults.totalNanos()).isEqualTo(SECONDS.toNanos(10));
    assertThat(defaults.maxBytes()).isEqualTo(2L * 1024 * 1024);
    assertThat(defaults.off()).isFalse();
    assertThat(LingeringClose.Settings.of(ConnectionConfig.builder().build(), metrics))
        .as("the builder presets the defaults")
        .isEqualTo(defaults);
  }

  /// `0` in any of the three bounds switches the linger off: the connection is closed at once
  @Test
  void zeroBoundClosesAtOnce() {
    for (LingeringClose.Settings off :
        List.of(
            settings(0, TOTAL_SECONDS, MAX_BYTES),
            settings(IDLE_SECONDS, 0, MAX_BYTES),
            settings(IDLE_SECONDS, TOTAL_SECONDS, 0))) {
      HalfClosableEmbeddedChannel other =
          new HalfClosableEmbeddedChannel(EmbeddedChannel.builder().ticker(ticker));
      LingeringClose.closeAfter(other.writeAndFlush(bytes(1)), off);
      assertThat(other.isActive()).as(off.toString()).isFalse();
      assertThat(other.isOutputShutdown()).isFalse();
      other.finishAndReleaseAll();
    }
    assertThat(lingerBounds()).isZero();
  }

  /// The shutdown drain closes a lingering connection at once, not counted, and passes the event
  @Test
  void shutdownClosesTheLingerAtOnce() {
    List<Object> events = new ArrayList<>();
    channel
        .pipeline()
        .addLast(
            new ChannelInboundHandlerAdapter() {
              @Override
              public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
                events.add(evt);
              }
            });
    linger();
    connections.drain();
    assertThat(channel.isActive()).isFalse();
    assertThat(events).containsExactly(TrackIngressConnectionsHandler.ShutdownEvent.SHUTDOWN);
    assertThat(channel.runScheduledPendingTasks()).as("no timer left").isEqualTo(-1);
    ticker.advance(TOTAL_SECONDS, SECONDS);
    channel.runPendingTasks();
    assertThat(lingerBounds()).isZero();
  }

  /// An answer that completes after the drain reached the connection closes it at once
  @Test
  void answerAfterTheDrainClosesAtOnce() {
    ChannelFuture answer = answer();
    connections.drain();
    assertThat(channel.isActive()).as("nothing lingers yet, the drain leaves it").isTrue();
    LingeringClose.start(answer, settings);
    assertThat(channel.isActive()).isFalse();
    assertThat(channel.isOutputShutdown()).isFalse();
  }

  /// A user event other than the shutdown leaves the linger and is passed on
  @Test
  void otherEventKeepsTheLinger() {
    linger();
    channel.pipeline().fireUserEventTriggered("other");
    assertThat(channel.isActive()).isTrue();
  }

  private LingeringClose.Settings settings(int idleSeconds, int totalSeconds, long maxBytes) {
    return LingeringClose.Settings.of(
        ConnectionConfig.builder()
            .lingerIdleSeconds(idleSeconds)
            .lingerTotalSeconds(totalSeconds)
            .lingerMaxBytes(maxBytes)
            .build(),
        metrics);
  }

  private void linger() {
    LingeringClose.closeAfter(answer(), settings);
    channel.releaseOutbound();
    assertThat(channel.isOutputShutdown()).isTrue();
  }

  private ChannelFuture answer() {
    return channel.writeAndFlush(Unpooled.copiedBuffer("answer", StandardCharsets.US_ASCII));
  }

  private static ByteBuf bytes(int length) {
    return Unpooled.buffer(length).writeZero(length);
  }

  private long lingerBounds() {
    return metrics
        .ingressTimeoutCounter
        .labelValues(SanitizeHostHandler.NIL_HOST, LINGER)
        .getLongValue();
  }
}
