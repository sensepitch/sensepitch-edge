package org.sensepitch.edge;

import static io.netty.util.concurrent.Ticker.newMockTicker;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.concurrent.MockTicker;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/// The receive timeout of the plain HTTP listener, see [PlainHttpReceiveTimeoutHandler], on the
/// pipeline of [Proxy#addPlainHttpHandlers] with the default `receiveTimeoutSeconds` of
/// [ConnectionConfig#DEFAULT], 30 seconds, and a mock ticker.
///
/// @author Jens Wilke
class PlainHttpReceiveTimeoutTest {

  static final String HEAD_WITHOUT_END = "GET /path HTTP/1.1\r\nHost: withprotection.com\r\n";

  final MockTicker ticker = newMockTicker();

  /// Whether each future the shutdown waited for was done when the wait started; the first is the
  /// drain of the connections, see [Proxy#shutdown()]
  final List<Boolean> shutdownWaitsDone = new ArrayList<>();

  final Proxy proxy =
      new Proxy(
          CompleteTest.COMMON_CONFIG,
          new RequestLogCapture(),
          System::nanoTime,
          LockSupport::parkNanos,
          (future, millis) -> {
            shutdownWaitsDone.add(future.isDone());
            // the drain is not waited for, a connection left open shows as not done
            return shutdownWaitsDone.size() == 1
                ? future.isDone()
                : Proxy.awaitUninterruptibly(future, millis);
          },
          channel -> {});
  final EmbeddedChannel channel;

  {
    // don't let the timer start at 0, which is never the case
    ticker.advance(123, SECONDS);
    channel =
        EmbeddedChannel.builder()
            .ticker(ticker)
            .handlers(
                new ChannelInitializer<EmbeddedChannel>() {
                  @Override
                  protected void initChannel(EmbeddedChannel ch) {
                    proxy.addPlainHttpHandlers(ch.pipeline());
                  }
                })
            .build();
  }

  @AfterEach
  void tearDown() {
    channel.finishAndReleaseAll();
    proxy.shutdown();
  }

  /// A connection that sends no byte gets a 408 too, as on the TLS listener once TLS is
  /// established
  @Test
  void noByteAtAll_408AfterReceiveTimeout() {
    advance(29);
    assertThat(channel.isActive()).isTrue();
    assertThat(timeouts()).isZero();
    advance(1);
    assertTimeoutAnswered();
  }

  /// Bytes of the head do not move the timer, so a trickled head is bounded from accept
  @Test
  void partialHead_408AfterReceiveTimeoutFromAccept() {
    advance(20);
    send(HEAD_WITHOUT_END);
    advance(9);
    send("Accept: */*\r\n");
    assertThat(channel.isActive()).isTrue();
    advance(1);
    assertTimeoutAnswered();
  }

  @Test
  void completeHeadInTime_redirectAndNoTimeout() {
    advance(29);
    send(HEAD_WITHOUT_END + "\r\n");
    String response = readResponse();
    assertThat(response).startsWith("HTTP/1.1 308").contains("https://withprotection.com");
    advance(30);
    assertThat(channel.isActive()).isFalse();
    assertThat((Object) channel.readOutbound()).isNull();
    assertThat(timeouts()).isZero();
  }

  @Test
  void closedBeforeTimeout_noResponseAndNoCount() {
    send(HEAD_WITHOUT_END);
    advance(10);
    channel.close();
    advance(30);
    assertThat((Object) channel.readOutbound()).isNull();
    assertThat(timeouts()).isZero();
  }

  /// Netty fires `channelInactive` in a later event-loop task than the close, so the timer can be
  /// due in between; it neither answers nor counts. The close future listener runs in that window.
  @Test
  void dueBetweenCloseAndInactive_ignored() {
    AtomicLong nextScheduled = new AtomicLong();
    channel
        .closeFuture()
        .addListener(
            future -> {
              ticker.advance(30, SECONDS);
              nextScheduled.set(channel.runScheduledPendingTasks());
            });
    channel.close();
    assertThat(nextScheduled).hasValue(-1);
    assertThat((Object) channel.readOutbound()).isNull();
    assertThat(timeouts()).isZero();
  }

  /// The shutdown drain closes a connection that has sent no byte at once, without a 408, so the
  /// shutdown does not wait for it until its deadline
  @Test
  void shutdownWithoutByte_closedAtOnceAndDrainDone() {
    advance(5);
    proxy.shutdown();
    assertThat(channel.isOpen()).isFalse();
    assertThat(shutdownWaitsDone).first().isEqualTo(true);
    assertThat((Object) channel.readOutbound()).isNull();
    assertThat(timeouts()).isZero();
  }

  /// A partial head is no request yet, the connection is closed like an idle one
  @Test
  void shutdownWithPartialHead_closedWithoutResponse() {
    send(HEAD_WITHOUT_END);
    fireShutdown();
    assertThat(channel.isOpen()).isFalse();
    assertThat((Object) channel.readOutbound()).isNull();
    advance(30);
    assertThat(timeouts()).isZero();
  }

  /// A head that is complete before the shutdown still gets its redirect
  @Test
  void headBeforeShutdown_redirect() {
    send(HEAD_WITHOUT_END + "\r\n");
    fireShutdown();
    assertThat(readResponse()).startsWith("HTTP/1.1 308").contains("https://withprotection.com");
    assertThat(channel.isOpen()).isFalse();
    assertThat(timeouts()).isZero();
  }

  /// A head and a shutdown in one read: the head is in, the shutdown leaves the connection to the
  /// redirect, which is answered with its own close
  @Test
  void shutdownAfterHeadWithoutResponse_leftOpenForTheRedirect() {
    channel.pipeline().addLast(new ChannelInboundHandlerAdapter());
    channel.pipeline().remove(HttpToHttpsRedirectHandler.class);
    send(HEAD_WITHOUT_END + "\r\n");
    fireShutdown();
    assertThat(channel.isOpen()).isTrue();
    advance(30);
    assertThat(timeouts()).isZero();
  }

  /// The drain after the 408 changes nothing, the timeout is counted once
  @Test
  void shutdownAfterTimeout_countedOnce() {
    advance(30);
    assertTimeoutAnswered();
    fireShutdown();
    assertThat((Object) channel.readOutbound()).isNull();
    assertThat(timeouts()).isEqualTo(1);
  }

  /// Other user events pass the handler
  @Test
  void otherUserEvent_passedOn() {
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
    channel.pipeline().fireUserEventTriggered("other");
    assertThat(events).containsExactly("other");
    assertThat(channel.isOpen()).isTrue();
  }

  private void fireShutdown() {
    channel
        .pipeline()
        .fireUserEventTriggered(TrackIngressConnectionsHandler.ShutdownEvent.SHUTDOWN);
    channel.runPendingTasks();
  }

  private void assertTimeoutAnswered() {
    assertThat(channel.isActive()).isFalse();
    String response = readResponse();
    assertThat(response).startsWith("HTTP/1.1 408").containsIgnoringCase("connection: close");
    assertThat(timeouts()).isEqualTo(1);
    advance(30);
    assertThat(timeouts()).isEqualTo(1);
  }

  private void advance(long seconds) {
    ticker.advance(seconds, SECONDS);
    channel.runPendingTasks();
  }

  private void send(String bytes) {
    channel.writeInbound(Unpooled.copiedBuffer(bytes, StandardCharsets.US_ASCII));
  }

  /// The encoded response, all buffers the codec wrote
  private String readResponse() {
    StringBuilder sb = new StringBuilder();
    ByteBuf buf;
    while ((buf = channel.readOutbound()) != null) {
      sb.append(buf.toString(StandardCharsets.US_ASCII));
      buf.release();
    }
    return sb.toString();
  }

  /// The receive timeouts of the plain listener, asserting that none was counted under another
  /// ingress, e.g. [SanitizeHostHandler#NIL_HOST] as before 2026-11-30
  private long timeouts() {
    assertThat(timeouts(SanitizeHostHandler.NIL_HOST)).isZero();
    return timeouts(SanitizeHostHandler.PLAIN_HTTP);
  }

  private long timeouts(String ingress) {
    return proxy
        .metrics()
        .ingressTimeoutCounter
        .labelValues(ingress, IngressTimeoutHandler.RECEIVE_HEAD)
        .getLongValue();
  }
}
