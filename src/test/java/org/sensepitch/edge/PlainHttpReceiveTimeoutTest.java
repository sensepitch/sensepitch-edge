package org.sensepitch.edge;

import static io.netty.util.concurrent.Ticker.newMockTicker;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.concurrent.MockTicker;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;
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
  final Proxy proxy = new Proxy(CompleteTest.COMMON_CONFIG, new RequestLogCapture());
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

  private long timeouts() {
    return proxy
        .metrics()
        .ingressTimeoutCounter
        .labelValues(SanitizeHostHandler.NIL_HOST, IngressTimeoutHandler.RECEIVE_HEAD)
        .getLongValue();
  }
}
