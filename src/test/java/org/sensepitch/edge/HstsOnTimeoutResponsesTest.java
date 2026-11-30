package org.sensepitch.edge;

import static io.netty.util.concurrent.Ticker.newMockTicker;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.sensepitch.edge.IngressTimeoutHandler.RECEIVE_AFTER_SEND;
import static org.sensepitch.edge.IngressTimeoutHandler.RECEIVE_BODY_IDLE;
import static org.sensepitch.edge.IngressTimeoutHandler.RECEIVE_HEAD;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.concurrent.MockTicker;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/// The answers of [IngressTimeoutHandler] carry the default `Strict-Transport-Security`
/// policy of [StrictTransportSecurityHandler], checked as bytes through the production pipeline of
/// the TLS listener, [Proxy#newHttpServerCodec] and [Proxy#addHttpHandlers], with a simulated
/// clock. The receive timeout of [CompleteTest#COMMON_CONFIG] is the default of
/// [ConnectionConfig#DEFAULT], 30 seconds.
///
/// @author Jens Wilke
class HstsOnTimeoutResponsesTest {

  static final String HSTS_LINE = "strict-transport-security: max-age=31536000\r\n";

  final MockTicker ticker = newMockTicker();
  final RequestLogCapture requestLog = new RequestLogCapture();
  final Proxy proxy = new Proxy(CompleteTest.COMMON_CONFIG, requestLog);
  final int receiveTimeoutSeconds =
      CompleteTest.COMMON_CONFIG.listen().connection() != null
          ? CompleteTest.COMMON_CONFIG.listen().connection().receiveTimeoutSeconds()
          : ConnectionConfig.DEFAULT.receiveTimeoutSeconds();

  {
    // don't let the timer start at 0, which is never the case
    ticker.advance(123, SECONDS);
  }

  final EmbeddedChannel channel =
      EmbeddedChannel.builder()
          .ticker(ticker)
          .handlers(
              new ChannelInitializer<EmbeddedChannel>() {
                @Override
                protected void initChannel(EmbeddedChannel ch) {
                  ch.pipeline().addLast(TestTls.HANDLER, proxy.newHttpServerCodec());
                  proxy.addHttpHandlers(ch.pipeline());
                }
              })
          .build();

  @AfterEach
  void tearDown() {
    channel.finishAndReleaseAll();
    proxy.shutdown();
  }

  /// A connection that sends no byte gets the `408` of the receive timeout, with the policy
  @Test
  void noBytesGetA408WithHsts() {
    String response = expire();
    assertRequestTimeout(response);
    assertThat(timeouts(SanitizeHostHandler.NIL_HOST, RECEIVE_HEAD)).isEqualTo(1);
  }

  /// A partial request head gets the `408` of the receive timeout, with the policy
  @Test
  void partialHeadGetsA408WithHsts() {
    assertThat(send("GET / HTTP/1.1\r\nHost: exa")).isEmpty();
    String response = expire();
    assertRequestTimeout(response);
    assertThat(timeouts(SanitizeHostHandler.NIL_HOST, RECEIVE_HEAD)).isEqualTo(1);
  }

  /// A static site answers a request with a body at once, before the body: that early answer
  /// carries the policy. The rest of the body then stalls, and the receive timeout closes the
  /// connection without a second response, counted as `receive_after_send` (the stand-in TLS
  /// handler has no SNI name, so the ingress is the nil host once the request was logged). A `408`
  /// of a stalled body needs an upstream, which this pipeline cannot connect; see
  /// `TimeoutsTest` for that path.
  @Test
  void stalledBodyAfterEarlyStaticAnswerGetsNoSecondResponse() {
    String response =
        send("POST / HTTP/1.1\r\nHost: example.com\r\nContent-Length: 100\r\n\r\npartial body");
    assertThat(response).startsWith("HTTP/1.1 200 OK\r\n").endsWith("a test response");
    assertSingleHstsAndClose(response);
    assertThat(expire()).isEmpty();
    assertThat(channel.isActive()).isFalse();
    assertThat(timeouts(SanitizeHostHandler.NIL_HOST, RECEIVE_AFTER_SEND)).isEqualTo(1);
    assertThat(timeouts("example.com", RECEIVE_BODY_IDLE)).isZero();
  }

  /// Moves the clock to the receive timeout and returns what was written then
  private String expire() {
    ticker.advance(receiveTimeoutSeconds - 1, SECONDS);
    channel.runPendingTasks();
    assertThat(channel.isActive()).isTrue();
    assertThat(read()).isEmpty();
    ticker.advance(1, SECONDS);
    channel.runPendingTasks();
    return read();
  }

  /// Exactly one `408` with one HSTS line, `Connection: close`, and the connection closed
  private void assertRequestTimeout(String response) {
    assertThat(response).startsWith("HTTP/1.1 408 Request Timeout\r\n");
    assertSingleHstsAndClose(response);
    assertThat(channel.isActive()).isFalse();
  }

  /// One response, whose head has exactly one HSTS line with the default policy and
  /// `Connection: close`
  private static void assertSingleHstsAndClose(String response) {
    assertThat(response.split("HTTP/1.1 ", -1)).hasSize(2);
    String head = response.substring(0, response.indexOf("\r\n\r\n") + 2).toLowerCase();
    assertThat(head.split(HSTS_LINE, -1)).hasSize(2);
    assertThat(head).contains("connection: close\r\n");
  }

  private long timeouts(String ingress, String phase) {
    return proxy.metrics().ingressTimeoutCounter.labelValues(ingress, phase).getLongValue();
  }

  private String send(String request) {
    channel.writeInbound(Unpooled.copiedBuffer(request, StandardCharsets.US_ASCII));
    return read();
  }

  private String read() {
    StringBuilder sb = new StringBuilder();
    ByteBuf buf;
    while ((buf = channel.readOutbound()) != null) {
      sb.append(buf.toString(StandardCharsets.US_ASCII));
      buf.release();
    }
    return sb.toString();
  }
}
