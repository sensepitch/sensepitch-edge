package org.sensepitch.edge;

import static io.netty.util.concurrent.Ticker.newMockTicker;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.concurrent.MockTicker;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/// Which answers of the production pipelines close in stages, see [LingeringClose]: those to an
/// incomplete request linger, those after a complete request close at once. Bytes run through the
/// TLS listener's pipeline ([Proxy#newHttpServerCodec], [Proxy#addHttpHandlers]) and the plain
/// HTTP listener's ([Proxy#addPlainHttpHandlers]) on a [HalfClosableEmbeddedChannel] with a
/// simulated clock. The bounds themselves are tested in [LingeringCloseTest], the timeouts and an
/// early upstream response in [TimeoutsTest].
///
/// @author Jens Wilke
class LingeringCloseSitesTest {

  static final int LIMIT = 10;

  final MockTicker ticker = newMockTicker();
  Proxy proxy = newProxy(ConnectionConfig.DEFAULT.toBuilder().maxRequestBodyBytes(LIMIT).build());

  {
    // don't let the timer start at 0, which is never the case
    ticker.advance(123, SECONDS);
  }

  HalfClosableEmbeddedChannel channel;

  @AfterEach
  void tearDown() {
    channel.finishAndReleaseAll();
    proxy.shutdown();
  }

  // TLS listener

  /// A head over the header size limit gets a 431 while the client may still send the rest of it
  /// and a body: the connection lingers, drops what follows and closes on the idle bound
  @Test
  void headerTooLargeLingers() {
    tlsListener();
    String response =
        send("GET / HTTP/1.1\r\nHost: example.com\r\nX-Big: " + "a".repeat(9000) + "\r\n");
    assertThat(response).startsWith("HTTP/1.1 431 ");
    assertLingers();
    assertThat(send("more of the header")).isEmpty();
    ticker.advance(ConnectionConfig.DEFAULT.lingerIdleSeconds(), SECONDS);
    channel.runPendingTasks();
    assertThat(channel.isActive()).isFalse();
    assertThat(lingerBounds()).isEqualTo(1);
  }

  /// A `Content-Length` over `maxRequestBodyBytes` gets a 413 before the body: the connection
  /// lingers until the client closes, not counted
  @Test
  void bodyTooLargeLingers() {
    tlsListener();
    String response =
        send("POST / HTTP/1.1\r\nHost: example.com\r\nContent-Length: " + (LIMIT + 1) + "\r\n\r\n");
    assertThat(response).startsWith("HTTP/1.1 413 ");
    assertLingers();
    assertThat(send("x".repeat(LIMIT + 1))).isEmpty();
    channel.close();
    assertThat(lingerBounds()).isZero();
  }

  /// A body refused by the method policy also closes in stages after its 400.
  @Test
  void bodyNotAllowedLingers() {
    tlsListener();
    assertThat(send("GET / HTTP/1.1\r\nHost: example.com\r\nContent-Length: 5\r\n\r\n"))
        .startsWith("HTTP/1.1 400 ");
    assertLingers();
    assertThat(send("hello")).isEmpty();
    assertLingers();
  }

  /// A request complete with its head, answered with `Connection: close`, closes at once
  @Test
  void completeRequestClosesAtOnce() {
    tlsListener();
    String response = send("GET / HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n");
    assertThat(response).startsWith("HTTP/1.1 200 ");
    assertClosedAtOnce();
  }

  /// A partial head gets the 408 of the receive timeout, before a site added a
  /// [DownstreamHandler], so [IngressTimeoutHandler] writes it itself: it lingers
  @Test
  void partialHead408Lingers() {
    tlsListener();
    send("GET / HTTP/1.1\r\nHost: exa");
    ticker.advance(ConnectionConfig.DEFAULT.receiveTimeoutSeconds(), SECONDS);
    channel.runPendingTasks();
    assertThat(read()).startsWith("HTTP/1.1 408 ");
    assertLingers();
  }

  // plain HTTP listener

  /// A `POST` is redirected on its head, before the body: the connection lingers and drops it
  @Test
  void plainRedirectOfPostLingers() {
    plainListener();
    String response =
        send("POST /form HTTP/1.1\r\nHost: withprotection.com\r\nContent-Length: 5\r\n\r\n");
    assertThat(response).startsWith("HTTP/1.1 308 ");
    assertLingers();
    assertThat(send("hello")).isEmpty();
    assertThat(channel.isActive()).isTrue();
  }

  /// A head the codec cannot decode gets a 400 while the client may still be sending: it lingers
  @Test
  void plainBadRequestLineLingers() {
    plainListener();
    String response = send("GET / HTTP/1.1 garbage\r\nHost: withprotection.com\r\n\r\n");
    assertThat(response).startsWith("HTTP/1.1 400 ");
    assertLingers();
  }

  /// A `GET` is complete with its head: the redirect closes at once, as does the 400 of an unknown
  /// host
  @Test
  void plainRedirectOfGetClosesAtOnce() {
    plainListener();
    assertThat(send("GET / HTTP/1.1\r\nHost: withprotection.com\r\n\r\n"))
        .startsWith("HTTP/1.1 308 ");
    assertClosedAtOnce();
    plainListener();
    assertThat(send("GET / HTTP/1.1\r\nHost: unknown.example\r\n\r\n")).startsWith("HTTP/1.1 400 ");
    assertClosedAtOnce();
  }

  /// The 408 of a head that did not arrive in time lingers: the client may still be sending it
  @Test
  void plainReceiveTimeoutLingers() {
    plainListener();
    send("GET / HTTP/1.1\r\n");
    ticker.advance(ConnectionConfig.DEFAULT.receiveTimeoutSeconds(), SECONDS);
    channel.runPendingTasks();
    assertThat(read()).startsWith("HTTP/1.1 408 ");
    assertLingers();
    ticker.advance(ConnectionConfig.DEFAULT.lingerTotalSeconds(), SECONDS);
    channel.runPendingTasks();
    assertThat(channel.isActive()).isFalse();
    assertThat(lingerBounds()).isEqualTo(1);
  }

  // the bounds from listen.connection

  /// Bounds other than the defaults apply on both listeners: the idle bound to a 431 and a 408,
  /// the byte bound to the redirect of a `POST`
  @Test
  void configuredBoundsApply() {
    useConnection(
        ConnectionConfig.DEFAULT.toBuilder().lingerIdleSeconds(5).lingerMaxBytes(100).build());
    tlsListener();
    assertThat(send("GET / HTTP/1.1\r\nHost: example.com\r\nX-Big: " + "a".repeat(9000) + "\r\n"))
        .startsWith("HTTP/1.1 431 ");
    assertClosedAfterIdleSeconds(5);
    plainListener();
    send("GET / HTTP/1.1\r\n");
    ticker.advance(ConnectionConfig.DEFAULT.receiveTimeoutSeconds(), SECONDS);
    channel.runPendingTasks();
    assertThat(read()).startsWith("HTTP/1.1 408 ");
    assertClosedAfterIdleSeconds(5);
    plainListener();
    assertThat(
            send("POST /form HTTP/1.1\r\nHost: withprotection.com\r\nContent-Length: 200\r\n\r\n"))
        .startsWith("HTTP/1.1 308 ");
    assertLingers();
    send("x".repeat(100));
    assertThat(channel.isActive()).isTrue();
    send("x");
    assertThat(channel.isActive()).isFalse();
    assertThat(lingerBounds()).isEqualTo(3);
  }

  /// A bound of `0` switches the staged close off: the answers to an incomplete request close at
  /// once on both listeners, as before the staged close
  @Test
  void zeroBoundClosesAtOnce() {
    useConnection(ConnectionConfig.DEFAULT.toBuilder().lingerTotalSeconds(0).build());
    tlsListener();
    assertThat(send("GET / HTTP/1.1\r\nHost: example.com\r\nX-Big: " + "a".repeat(9000) + "\r\n"))
        .startsWith("HTTP/1.1 431 ");
    assertClosedAtOnce();
    plainListener();
    assertThat(send("POST /form HTTP/1.1\r\nHost: withprotection.com\r\nContent-Length: 5\r\n\r\n"))
        .startsWith("HTTP/1.1 308 ");
    assertClosedAtOnce();
    plainListener();
    send("GET / HTTP/1.1\r\n");
    ticker.advance(ConnectionConfig.DEFAULT.receiveTimeoutSeconds(), SECONDS);
    channel.runPendingTasks();
    assertThat(read()).startsWith("HTTP/1.1 408 ");
    assertClosedAtOnce();
    assertThat(lingerBounds()).isZero();
  }

  private void assertClosedAfterIdleSeconds(int seconds) {
    assertLingers();
    ticker.advance(seconds - 1, SECONDS);
    channel.runPendingTasks();
    assertThat(channel.isActive()).isTrue();
    ticker.advance(1, SECONDS);
    channel.runPendingTasks();
    assertThat(channel.isActive()).isFalse();
  }

  private void useConnection(ConnectionConfig connection) {
    proxy.shutdown();
    proxy = newProxy(connection);
  }

  private static Proxy newProxy(ConnectionConfig connection) {
    return new Proxy(
        CompleteTest.COMMON_CONFIG.toBuilder()
            .listen(CompleteTest.COMMON_CONFIG.listen().toBuilder().connection(connection).build())
            .build(),
        new RequestLogCapture());
  }

  private void tlsListener() {
    open(
        pipeline -> {
          pipeline.addLast(TestTls.HANDLER, proxy.newHttpServerCodec());
          proxy.addHttpHandlers(pipeline);
        });
  }

  private void plainListener() {
    open(proxy::addPlainHttpHandlers);
  }

  private void open(Consumer<ChannelPipeline> pipeline) {
    if (channel != null) {
      channel.finishAndReleaseAll();
    }
    channel =
        new HalfClosableEmbeddedChannel(
            EmbeddedChannel.builder()
                .ticker(ticker)
                .handlers(
                    new ChannelInitializer<EmbeddedChannel>() {
                      @Override
                      protected void initChannel(EmbeddedChannel ch) {
                        pipeline.accept(ch.pipeline());
                      }
                    }));
  }

  /// The answer was written, the output is shut down and the connection is open, dropping input
  private void assertLingers() {
    assertThat(channel.isOutputShutdown()).isTrue();
    assertThat(channel.isActive()).isTrue();
    assertThat(LingeringClose.isLingering(channel)).isTrue();
  }

  private void assertClosedAtOnce() {
    assertThat(channel.isActive()).isFalse();
    assertThat(channel.isOutputShutdown()).isFalse();
  }

  private long lingerBounds() {
    return proxy
        .metrics()
        .ingressTimeoutCounter
        .labelValues(SanitizeHostHandler.NIL_HOST, LingeringClose.LINGER)
        .getLongValue();
  }

  private String send(String bytes) {
    channel.writeInbound(Unpooled.copiedBuffer(bytes, StandardCharsets.US_ASCII));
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
