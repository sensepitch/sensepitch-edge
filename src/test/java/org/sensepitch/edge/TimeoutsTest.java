package org.sensepitch.edge;

import static io.netty.util.concurrent.Ticker.newMockTicker;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.sensepitch.edge.IngressTimeoutHandler.RECEIVE_BODY_IDLE;
import static org.sensepitch.edge.IngressTimeoutHandler.RECEIVE_BODY_RATE;
import static org.sensepitch.edge.IngressTimeoutHandler.RECEIVE_BODY_TOTAL;
import static org.sensepitch.edge.IngressTimeoutHandler.RECEIVE_HANDSHAKE;
import static org.sensepitch.edge.IngressTimeoutHandler.RECEIVE_HEAD;
import static org.sensepitch.edge.IngressTimeoutHandler.SEND_BODY_IDLE;
import static org.sensepitch.edge.LingeringClose.LINGER;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.AbstractScheduledEventExecutor;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.MockTicker;
import io.netty.util.concurrent.Promise;
import java.lang.reflect.Field;
import java.net.ConnectException;
import java.nio.channels.ClosedChannelException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/// Ingress and upstream timeouts on a mock ticker: the responses, the counters and the request log.
/// The single completion of a response timeout, also with a delayed error write or an upstream
/// still connecting, is a step chain in [ResponseTimeoutBDDTest], the place for new response
/// timeout scenarios.
///
/// @author Jens Wilke
class TimeoutsTest {

  ConnectionConfig cfg =
      ConnectionConfig.builder()
          .receiveTimeoutSeconds(10)
          .sendTimeoutSeconds(20)
          .httpResponseTimeoutSeconds(30)
          .receiveBodyTimeoutSeconds(25)
          .build();

  ProxyMetrics proxyMetrics = new ProxyMetrics();

  MockTicker ticker = newMockTicker();

  {
    // don't let the timer start at 0, which is never the case
    ticker.advance(123, SECONDS);
  }

  @RegisterExtension LogCapture logs = new LogCapture();

  RequestLogCapture requestLogCapture = new RequestLogCapture();
  RequestLogger requestLog = requestLogCapture.plainText();

  EmbeddedChannel upstreamChannel;

  /// When set, the upstream channel forwards its responses with the production [ForwardHandler]
  /// and its flushes are held by this blocker, so a body it does not take pauses the client reads
  FlowAndExceptionTest.FlushBlocker upstreamFlushBlocker;

  /// When set, [MockUpstream] leaves the connect pending in [#pendingConnect]
  boolean deferConnect;

  Promise<Channel> pendingConnect;

  /// Upstream connections opened by [MockUpstream]
  int upstreamConnects;

  /// Keeps writes to the client pending while holding, e.g. for a slow reader; one per pipeline
  FlowAndExceptionTest.HeldWrites heldWrites;

  /// The pipeline is built on a [HalfClosableEmbeddedChannel], see [#useHalfClosableChannel()]
  boolean halfClosable;

  EmbeddedChannel ingressChannel = ingressChannel(cfg);

  /// The ingress pipeline under test with the connection configuration
  private EmbeddedChannel ingressChannel(ConnectionConfig config) {
    return ingressChannel(config, TestTls.HANDLER);
  }

  /// The ingress pipeline under test with the connection configuration and the TLS stand-in
  private EmbeddedChannel ingressChannel(ConnectionConfig config, TlsSessionHandler tls) {
    heldWrites = new FlowAndExceptionTest.HeldWrites();
    EmbeddedChannel.Builder builder =
        EmbeddedChannel.builder()
            .ticker(ticker)
            .handlers(
                heldWrites,
                tls,
                new RequestLoggingHandler(proxyMetrics, requestLog),
                new IngressTimeoutHandler(config, proxyMetrics),
                new DownstreamHandler(new MockUpstream(), proxyMetrics),
                new ExceptionHandler(proxyMetrics));
    return halfClosable ? new HalfClosableEmbeddedChannel(builder) : builder.build();
  }

  /// Replaces the pipeline of the test with one on a [HalfClosableEmbeddedChannel], on which a
  /// connection ending after an incomplete request lingers, see [LingeringClose]
  private HalfClosableEmbeddedChannel useHalfClosableChannel() {
    halfClosable = true;
    useConfig(cfg);
    return (HalfClosableEmbeddedChannel) ingressChannel;
  }

  /// Replaces the pipeline of the test with one of another connection configuration
  private void useConfig(ConnectionConfig config) {
    ingressChannel.close();
    ingressChannel = ingressChannel(config);
  }

  /// With TLS established, a connection that sends no byte of a request gets a 408, also a
  /// preconnect of a browser (maintainer, 2026-11-29)
  @Test
  public void test408ResponseWhenTimeoutBeforeRequestReceived() {
    assertThat(ingressChannel.isActive()).isTrue();
    ticker.advance(9, SECONDS);
    rattle();
    assertThat(timeouts(SanitizeHostHandler.NIL_HOST, RECEIVE_HEAD)).isEqualTo(0);
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(timeouts(SanitizeHostHandler.NIL_HOST, RECEIVE_HEAD)).isEqualTo(1);
    assertThat(ingressChannel.isActive()).isFalse();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status().code()).isEqualTo(408);
    assertThat(response.headers().toString()).contains("connection: close");
  }

  /// Before the TLS handshake is complete there is no HTTP to answer with: the receive timeout
  /// closes the connection without a response, counted as a handshake timeout
  @Test
  public void timeoutBeforeTlsHandshakeClosesWithoutResponse() {
    ingressChannel.close();
    ingressChannel = ingressChannel(cfg, TestTls.BEFORE_HANDSHAKE);
    ticker.advance(10, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat((Object) ingressChannel.readOutbound()).isNull();
    assertThat(timeouts(SanitizeHostHandler.NIL_HOST, RECEIVE_HANDSHAKE)).isEqualTo(1);
    assertThat(timeouts(SanitizeHostHandler.NIL_HOST, RECEIVE_HEAD)).isEqualTo(0);
  }

  /// An idle connection closed before its receive timeout neither sends a 408 nor counts a
  /// `receive_head` timeout: closing cancels the pending timer in `channelInactive`.
  @Test
  public void closeIdleConnectionBeforeReceiveTimeout() {
    assertThat(ingressChannel.isActive()).isTrue();
    ticker.advance(9, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    ingressChannel.close();
    assertThat(ingressChannel.isActive()).isFalse();
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(timeouts(SanitizeHostHandler.NIL_HOST, RECEIVE_HEAD)).isEqualTo(0);
    assertThat((Object) ingressChannel.readOutbound()).isNull();
  }

  /// A receive timeout that becomes due after the channel closed but before `channelInactive` has
  /// cancelled the timer neither sends a 408 nor counts a `first_request` receive timeout. Netty
  /// fires `channelInactive` in a later event-loop task than the close, so the timer can run in
  /// between. The close future listener runs inside that window: the channel is closed and the
  /// inactive event is not delivered yet. There the time passes the deadline and the due timer
  /// runs.
  @Test
  public void readTimeoutDueBetweenCloseAndInactiveIsIgnored() {
    AtomicBoolean openInWindow = new AtomicBoolean(true);
    AtomicLong nextScheduledInWindow = new AtomicLong();
    ingressChannel
        .closeFuture()
        .addListener(
            future -> {
              openInWindow.set(ingressChannel.isOpen());
              ticker.advance(10, SECONDS);
              nextScheduledInWindow.set(ingressChannel.runScheduledPendingTasks());
            });
    ingressChannel.close();
    rattle();
    assertThat(openInWindow).isFalse();
    // the due timer ran in the window and did not reschedule itself
    assertThat(nextScheduledInWindow).hasValue(-1);
    assertThat(timeouts(SanitizeHostHandler.NIL_HOST, RECEIVE_HEAD)).isEqualTo(0);
    assertThat((Object) ingressChannel.readOutbound()).isNull();
    assertThat(requestLogCapture.outcomes()).doesNotContain(RequestOutcome.REQUEST_TIMEOUT);
    assertThat(logs.entries()).isEmpty();
  }

  /// After a response with keep alive the client has the receive timeout to send the next request,
  /// otherwise the connection is closed with 408. This happens for every idle keep-alive
  /// connection.
  @Test
  public void keepAliveIdleTimeout() {
    sendRequest("/empty-length");
    rattle();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.headers().toString()).contains("keep-alive: timeout=10");
    ticker.advance(9, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    response = ingressChannel.readOutbound();
    assertThat(response.status().code()).isEqualTo(408);
    assertThat(response.headers().toString()).contains("connection: close");
    assertThat(timeouts(SanitizeHostHandler.NIL_HOST, RECEIVE_HEAD)).isEqualTo(1);
  }

  /// The 408 of an idle keep-alive connection lingers, the next head was expected, also with the
  /// [DownstreamHandler] of the previous request in the pipeline, which writes it
  @Test
  public void keepAliveIdleTimeoutLingers() {
    HalfClosableEmbeddedChannel channel = useHalfClosableChannel();
    sendRequest("/empty-length");
    rattle();
    channel.releaseOutbound();
    ticker.advance(10, SECONDS);
    rattle();
    HttpResponse response = channel.readOutbound();
    assertThat(response.status().code()).isEqualTo(408);
    assertThat(channel.isOutputShutdown()).isTrue();
    assertThat(channel.isActive()).isTrue();
  }

  /// Receiving a part of the request moves the deadline, the timeout is rescheduled instead of
  /// firing when the original deadline passes.
  @Test
  public void receivingExtendsReceiveTimeout() {
    ticker.advance(5, SECONDS);
    rattle();
    // headers only, the request is not complete, the upstream stays silent
    ingressChannel.writeInbound(
        new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/no-response"));
    ticker.advance(5, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    ticker.advance(4, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status().code()).isEqualTo(408);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_HEAD)).isEqualTo(1);
    // the request headers were received, so the request is logged
    assertThat(requestLogCapture.outcomes()).containsExactly(RequestOutcome.REQUEST_TIMEOUT);
  }

  /// Status 200 but connection will be closed since content size unknown. No keep-alive header is
  /// added. A content type that is not multipart does not delimit the response either.
  @ParameterizedTest
  @ValueSource(strings = {"/unknown-length", "/unknown-length-text"})
  public void test200UnknownContent(String uri) {
    sendRequest(uri);
    rattle();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status().code()).isEqualTo(200);
    assertThat(response.headers().toString()).contains("connection: close");
    assertThat(response.headers().toString()).doesNotContain("keep-alive");
    assertThat(ingressChannel.isActive()).isFalse();
  }

  @Test
  public void test200EmptyContent() {
    sendRequest("/empty-length");
    rattle();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status().code()).isEqualTo(200);
    assertThat(response.headers().toString()).contains("connection: keep-alive");
    assertThat(response.headers().toString()).contains("keep-alive: timeout=10");
    assertThat(ingressChannel.isActive()).isTrue();
    rattle();
    sendRequest("/empty-length");
    response = ingressChannel.readOutbound();
    assertThat(ingressChannel.isActive()).isTrue();
    assertThat(response.status().code()).isEqualTo(200);
    assertThat(response.headers().toString()).contains("connection: keep-alive");
    assertThat(response.headers().toString()).contains("keep-alive: timeout=10");
  }

  @Test
  public void upstreamResponseTimeout() {
    sendRequest("/no-response");
    rattle();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response).isNull();
    ticker.advance(29, SECONDS);
    rattle();
    response = ingressChannel.readOutbound();
    assertThat(response).isNull();
    ticker.advance(1, SECONDS);
    rattle();
    response = ingressChannel.readOutbound();
    assertThat(response).isNotNull();
    assertThat(response.status().code()).isEqualTo(504);
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat(requestLogCapture.lines())
        .singleElement()
        .asString()
        .contains("GET /no-response HTTP/1.1 504");
    assertThat(requestLogCapture.outcomes()).containsExactly(RequestOutcome.UPSTREAM_TIMEOUT);
    assertOutcomeCount(RequestOutcome.UPSTREAM_TIMEOUT, 1);
    assertErrorCount("waiting", "timeout", 1);
    assertErrorCount("waiting", "other", 0);
  }

  /// Our own timeouts are counted as error type `timeout`, apart from unexpected errors
  void assertErrorCount(String phase, String type, long expected) {
    assertThat(
            proxyMetrics
                .ingressErrorCounter
                .labelValues(SanitizeHostHandler.MISSING_HOST, phase, type)
                .getLongValue())
        .isEqualTo(expected);
  }

  /// Timeouts of the ingress and phase. The ingress is `nil_host` when no request was read,
  /// otherwise `missing_host`, the test requests have no host header.
  long timeouts(String ingress, String phase) {
    return proxyMetrics.ingressTimeoutCounter.labelValues(ingress, phase).getLongValue();
  }

  /// The metric counts the outcome of the request log, see [ProxyMetrics#countRequestOutcome]. The
  /// requests have no host header, there is no [SanitizeHostHandler] in the pipeline.
  void assertOutcomeCount(RequestOutcome outcome, long expected) {
    assertThat(
            proxyMetrics
                .requestOutcomeCounter
                .labelValues(SanitizeHostHandler.MISSING_HOST, outcome.value())
                .getLongValue())
        .isEqualTo(expected);
  }

  @Test
  public void upstreamResponseTimeoutSecond() {
    sendRequest("/empty-length");
    rattle();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response).isNotNull();
    sendRequest("/no-response");
    rattle();
    response = ingressChannel.readOutbound();
    assertThat(response).isNull();
    ticker.advance(29, SECONDS);
    rattle();
    response = ingressChannel.readOutbound();
    assertThat(response).isNull();
    ticker.advance(1, SECONDS);
    rattle();
    response = ingressChannel.readOutbound();
    assertThat(response).isNotNull();
    assertThat(response.status().code()).isEqualTo(504);
    assertThat(ingressChannel.isActive()).isFalse();
  }

  @Test
  public void writeTimeout() {
    sendRequest("/no-response-initially-send-response-later-but-no-content");
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    ticker.advance(12, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    HttpResponse response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
    ingressChannel.writeAndFlush(response);
    assertThat(ingressChannel.isActive()).isTrue();
    ticker.advance(19, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    ingressChannel.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
    // no diagnostic line, the request log has the timeout, see ProxyLogger "Levels"
    assertThat(logs.messages(ExceptionHandler.class)).isEmpty();
    // logged when the connection closes, the timeout was reported first
    assertThat(requestLogCapture.outcomes()).containsExactly(RequestOutcome.RESPONSE_WRITE_TIMEOUT);
    assertOutcomeCount(RequestOutcome.RESPONSE_WRITE_TIMEOUT, 1);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, SEND_BODY_IDLE)).isEqualTo(1);
    assertErrorCount("responding", "timeout", 1);
    assertErrorCount("responding", "other", 0);
  }

  /// A slow read is bounded by the idle send timeout only, no total, decided in entry 8 of
  /// `doc/design/slow-client-protection-draft.md`: every completed write moves it. The upstream
  /// delivers the whole response at once; a client that takes one part just before the send
  /// timeout of 20 s elapses holds the connection for 10 parts, 190 s, nearly ten times the send
  /// timeout, and nothing is counted. Only a stall of the full send timeout closes it.
  @Test
  public void slowReadIsBoundedByTheIdleTimeoutOnly() {
    SlowSocket socket = slowSocket();
    sendRequest("/no-response");
    rattle();
    ingressChannel.writeAndFlush(chunkedResponse());
    for (int i = 0; i < 10; i++) {
      ingressChannel.writeAndFlush(new DefaultHttpContent(Unpooled.wrappedBuffer(BODY)));
    }
    ingressChannel.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
    assertThat(socket.pending()).isEqualTo(12);
    socket.complete();
    for (int i = 0; i < 10; i++) {
      ticker.advance(19, SECONDS);
      rattle();
      assertThat(ingressChannel.isActive()).isTrue();
      socket.complete();
    }
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, SEND_BODY_IDLE)).isZero();
    assertOutcomeCount(RequestOutcome.RESPONSE_WRITE_TIMEOUT, 0);
    // the client stops taking the response, the last content stays pending
    ticker.advance(19, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    assertThat(socket.pending()).isEqualTo(1);
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, SEND_BODY_IDLE)).isEqualTo(1);
    assertOutcomeCount(RequestOutcome.RESPONSE_WRITE_TIMEOUT, 1);
    assertThat(requestLogCapture.outcomes()).containsExactly(RequestOutcome.RESPONSE_WRITE_TIMEOUT);
  }

  /// While the client does not take the response, the channel becomes unwritable:
  /// [DownstreamHandler#channelWritabilityChanged] stops reading from the upstream and writes an
  /// empty buffer to flush, which passes [IngressTimeoutHandler] and is added to the outbound
  /// buffer. Neither writing it nor adding it moves the send timeout, only bytes taken by the
  /// client would, see entry 8 of `doc/design/slow-client-protection-draft.md`. Whether Netty
  /// completes the empty buffer only after the data queued before it is not tested here: the
  /// [SlowSocket] takes the outbound buffer in order.
  @Test
  public void flushWhileNotWritableIsNoProgress() {
    SlowSocket socket = slowSocket();
    sendRequest("/no-response");
    rattle();
    ingressChannel.writeAndFlush(chunkedResponse());
    ingressChannel.writeAndFlush(new DefaultHttpContent(Unpooled.wrappedBuffer(BODY)));
    socket.complete();
    ticker.advance(10, SECONDS);
    rattle();
    ingressChannel.unsafe().outboundBuffer().setUserDefinedWritability(1, false);
    rattle();
    assertThat(upstreamChannel.config().isAutoRead()).isFalse();
    assertThat(socket.pending()).isEqualTo(2);
    assertThat(socket.last()).isSameAs(Unpooled.EMPTY_BUFFER);
    // 20 s after the head was taken, not after the empty buffer was written
    ticker.advance(9, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, SEND_BODY_IDLE)).isEqualTo(1);
  }

  /// A slow but steady reader of one large part: the client takes 10000 of its 100000 bytes just
  /// before each 20 s of the send timeout elapse, no write completes for 190 s. The bytes taken
  /// from the outbound buffer count as progress, so the connection stays open and the response
  /// completes, nothing is counted. The part is above the high water mark, so the channel is not
  /// writable and [DownstreamHandler] queues an empty buffer behind it.
  @Test
  public void bytesTakenFromALargePartAreProgress() {
    SlowSocket socket = slowSocket();
    sendRequest("/no-response");
    rattle();
    ingressChannel.writeAndFlush(chunkedResponse());
    ingressChannel.writeAndFlush(new DefaultHttpContent(Unpooled.wrappedBuffer(new byte[100_000])));
    ingressChannel.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
    socket.complete();
    rattle();
    assertThat(ingressChannel.isWritable()).isFalse();
    for (int i = 0; i < 10; i++) {
      ticker.advance(19, SECONDS);
      rattle();
      assertThat(ingressChannel.isActive()).isTrue();
      socket.take(10_000);
    }
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, SEND_BODY_IDLE)).isZero();
    socket.completeAll();
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, SEND_BODY_IDLE)).isZero();
    assertOutcomeCount(RequestOutcome.RESPONSE_WRITE_TIMEOUT, 0);
    assertOutcomeCount(RequestOutcome.COMPLETED, 1);
  }

  /// A reader that stops taking bytes of a large part is closed by the send timeout. Without any
  /// byte taken it is closed 20 s after the last completed write. After a byte taken, the timeout
  /// notices the progress when it is due and runs another 20 s from then, so the stall is noticed
  /// 35 s after the byte taken at 5 s: the outbound buffer is looked at only when the timeout is
  /// due, see [IngressTimeoutHandler]. Counted once in both cases.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  public void noByteTakenForTheSendTimeoutCloses(boolean oneStepTaken) {
    SlowSocket socket = slowSocket();
    sendRequest("/no-response");
    rattle();
    ingressChannel.writeAndFlush(chunkedResponse());
    ingressChannel.writeAndFlush(new DefaultHttpContent(Unpooled.wrappedBuffer(new byte[100_000])));
    socket.complete();
    ticker.advance(5, SECONDS);
    rattle();
    if (oneStepTaken) {
      socket.take(10_000);
      // the timeout is due and sees the progress
      ticker.advance(15, SECONDS);
      rattle();
      assertThat(ingressChannel.isActive()).isTrue();
      ticker.advance(19, SECONDS);
    } else {
      ticker.advance(14, SECONDS);
    }
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, SEND_BODY_IDLE)).isEqualTo(1);
    assertOutcomeCount(RequestOutcome.RESPONSE_WRITE_TIMEOUT, 1);
    assertThat(requestLogCapture.outcomes()).containsExactly(RequestOutcome.RESPONSE_WRITE_TIMEOUT);
  }

  /// A response added to an empty outbound buffer is no progress: a client that takes no byte of
  /// it is closed 20 s after the response started
  @Test
  public void responseNotTakenAtAllCloses() {
    SlowSocket socket = slowSocket();
    sendRequest("/no-response");
    rattle();
    ingressChannel.writeAndFlush(chunkedResponse());
    ticker.advance(5, SECONDS);
    rattle();
    ingressChannel.writeAndFlush(new DefaultHttpContent(Unpooled.wrappedBuffer(BODY)));
    ticker.advance(14, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    assertThat(socket.pending()).isEqualTo(2);
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, SEND_BODY_IDLE)).isEqualTo(1);
    assertOutcomeCount(RequestOutcome.RESPONSE_WRITE_TIMEOUT, 1);
  }

  private static HttpResponse chunkedResponse() {
    HttpResponse response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
    HttpUtil.setTransferEncodingChunked(response, true);
    return response;
  }

  /// Puts a [SlowSocket] next to the transport of the ingress channel
  private SlowSocket slowSocket() {
    SlowSocket socket = new SlowSocket();
    ingressChannel.pipeline().addFirst(socket);
    return socket;
  }

  /// Stands in for the socket of a client that reads slowly: adds every write to the channel's
  /// outbound buffer, flushed, and takes nothing from it until the test does, in the order
  /// written, as the transport would. The embedded channel takes everything at once on a flush,
  /// which this handler holds back.
  private static final class SlowSocket extends ChannelOutboundHandlerAdapter {

    private ChannelHandlerContext ctx;
    private Object last;

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
      this.ctx = ctx;
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
      last = msg;
      buffer()
          .addMessage(
              msg, ctx.channel().config().getMessageSizeEstimator().newHandle().size(msg), promise);
      buffer().addFlush();
    }

    /// The outbound buffer is taken only when the test says so
    @Override
    public void flush(ChannelHandlerContext ctx) {}

    /// The client took the rest of the oldest pending message, its write completes
    void complete() {
      buffer().remove();
    }

    /// The client took every pending message
    void completeAll() {
      while (pending() > 0) {
        complete();
      }
    }

    /// The client took `bytes` of the oldest pending message, its write is not complete
    void take(long bytes) {
      buffer().progress(bytes);
    }

    int pending() {
      return buffer().size();
    }

    Object last() {
      return last;
    }

    private ChannelOutboundBuffer buffer() {
      return ctx.channel().unsafe().outboundBuffer();
    }
  }

  /// The upstream starts responding before the request body is complete, e.g. with an early 413.
  /// The connection does not stay open for another request: its output is shut down after the
  /// response, and the rest of the body is dropped until the client closes, see [LingeringClose].
  /// Neither the upstream nor a timeout sees it.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  public void earlyResponseLingersUntilTheClientCloses(boolean chunked) {
    HalfClosableEmbeddedChannel channel = useHalfClosableChannel();
    channel.writeInbound(requestWithBody("/early-response", chunked));
    rattle();
    HttpResponse response = channel.readOutbound();
    assertThat(response.status().code()).isEqualTo(200);
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("close");
    assertThat(response.headers().contains(LegacyHeaderNames.KEEP_ALIVE)).isFalse();
    channel.releaseOutbound();
    assertThat(channel.isOutputShutdown()).isTrue();
    ticker.advance(1, SECONDS);
    rattle();
    DefaultLastHttpContent rest = new DefaultLastHttpContent(Unpooled.wrappedBuffer(BODY));
    channel.writeInbound(rest);
    assertThat(rest.refCnt()).as("dropped").isZero();
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(channel.isActive()).as("the read moved the idle bound").isTrue();
    channel.close();
    assertThat((Object) channel.readOutbound()).isNull();
    assertThat(timeouts(SanitizeHostHandler.NIL_HOST, LINGER)).isZero();
    assertThat(requestLogCapture.lines())
        .singleElement()
        .asString()
        .contains("POST /early-response HTTP/1.1 200");
  }

  /// After an early response the client stops sending the body: the connection is closed after
  /// the idle bound of the linger, without a 408, the request was answered already
  @Test
  public void earlyResponseThenClientStalls() {
    HalfClosableEmbeddedChannel channel = useHalfClosableChannel();
    channel.writeInbound(requestWithBody("/early-response", false));
    rattle();
    HttpResponse response = channel.readOutbound();
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("close");
    ticker.advance(ConnectionConfig.DEFAULT.lingerIdleSeconds() - 1, SECONDS);
    rattle();
    assertThat(channel.isActive()).isTrue();
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(channel.isActive()).isFalse();
    assertThat((Object) channel.readOutbound()).isNull();
    // the request was logged, so like a keep-alive timeout it counts for the TLS server name
    assertThat(timeouts(SanitizeHostHandler.NIL_HOST, LINGER)).isEqualTo(1);
    assertThat(timeouts(SanitizeHostHandler.NIL_HOST, RECEIVE_HEAD)).isEqualTo(0);
    assertThat(requestLogCapture.outcomes())
        .hasSize(1)
        .doesNotContain(RequestOutcome.REQUEST_TIMEOUT);
  }

  /// A channel that cannot shut down its output is closed right after the early response
  @Test
  public void earlyResponseClosesAtOnceWithoutHalfClose() {
    ingressChannel.writeInbound(requestWithBody("/early-response", false));
    rattle();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("close");
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat(timeouts(SanitizeHostHandler.NIL_HOST, LINGER)).isZero();
  }

  /// A 408 for a stalled body, written by [DownstreamHandler#completeWithError], is followed by the
  /// linger, which closes after its idle bound: the client may still be sending the body
  @Test
  public void stalledBody408Lingers() {
    HalfClosableEmbeddedChannel channel = useHalfClosableChannel();
    channel.writeInbound(requestWithBody("/no-response", false));
    ticker.advance(10, SECONDS);
    rattle();
    assertOnlyResponse(HttpResponseStatus.REQUEST_TIMEOUT);
    assertThat(channel.isOutputShutdown()).isTrue();
    assertThat(channel.isActive()).isTrue();
    ticker.advance(ConnectionConfig.DEFAULT.lingerIdleSeconds(), SECONDS);
    rattle();
    assertThat(channel.isActive()).isFalse();
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_IDLE)).isEqualTo(1);
    // the request was logged, so it counts for the TLS server name
    assertThat(timeouts(SanitizeHostHandler.NIL_HOST, LINGER)).isEqualTo(1);
    assertThat(requestLogCapture.outcomes()).containsExactly(RequestOutcome.REQUEST_TIMEOUT);
  }

  /// The 408 of a connection that sent no request, written by [IngressTimeoutHandler] itself, is
  /// followed by the linger: a head was expected. The client's close ends it, not counted.
  @Test
  public void idle408LingersUntilTheClientCloses() {
    HalfClosableEmbeddedChannel channel = useHalfClosableChannel();
    ticker.advance(10, SECONDS);
    rattle();
    HttpResponse response = channel.readOutbound();
    assertThat(response.status()).isEqualTo(HttpResponseStatus.REQUEST_TIMEOUT);
    assertThat(channel.isOutputShutdown()).isTrue();
    assertThat(channel.isActive()).isTrue();
    channel.close();
    assertThat(timeouts(SanitizeHostHandler.NIL_HOST, RECEIVE_HEAD)).isEqualTo(1);
    assertThat(timeouts(SanitizeHostHandler.NIL_HOST, LINGER)).isZero();
  }

  /// A connection that ends after a complete request closes at once, also when it could linger:
  /// the client sends nothing more. Once with `Connection: close` of the client, once with the
  /// 504 of the response timeout, which [ExceptionHandler] writes with [LingeringClose#CLOSE].
  @ParameterizedTest
  @ValueSource(strings = {"/empty-length", "/no-response"})
  public void completeRequestClosesAtOnce(String uri) {
    HalfClosableEmbeddedChannel channel = useHalfClosableChannel();
    HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, uri);
    request.headers().set(HttpHeaderNames.CONNECTION, "close");
    channel.writeInbound(request, LastHttpContent.EMPTY_LAST_CONTENT);
    ticker.advance(30, SECONDS);
    rattle();
    HttpResponse response = channel.readOutbound();
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("close");
    assertThat(channel.isActive()).isFalse();
    assertThat(channel.isOutputShutdown()).isFalse();
  }

  /// A request that does not allow keep-alive gets `Connection: close` and the connection is closed
  /// after the response, the upstream response itself would allow keep-alive.
  @ParameterizedTest
  @ValueSource(strings = {"HTTP/1.1 close", "HTTP/1.0", "HTTP/1.0 close"})
  public void requestWithoutKeepAliveClosesConnection(String versionAndConnection) {
    String[] parts = versionAndConnection.split(" ");
    HttpRequest request =
        new DefaultHttpRequest(HttpVersion.valueOf(parts[0]), HttpMethod.GET, "/empty-length");
    if (parts.length > 1) {
      request.headers().set(HttpHeaderNames.CONNECTION, parts[1]);
    }
    ingressChannel.writeInbound(request, LastHttpContent.EMPTY_LAST_CONTENT);
    rattle();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status().code()).isEqualTo(200);
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("close");
    assertThat(ingressChannel.isActive()).isFalse();
  }

  /// An HTTP/1.0 client asking for keep-alive keeps the connection
  @Test
  public void http10KeepAliveStaysOpen() {
    HttpRequest request =
        new DefaultHttpRequest(HttpVersion.HTTP_1_0, HttpMethod.GET, "/empty-length");
    request.headers().set(HttpHeaderNames.CONNECTION, "keep-alive");
    ingressChannel.writeInbound(request, LastHttpContent.EMPTY_LAST_CONTENT);
    rattle();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("keep-alive");
    assertThat(ingressChannel.isActive()).isTrue();
  }

  /// The response delimits its end without a content length, so the connection can stay open
  @ParameterizedTest
  @ValueSource(strings = {"/chunked", "/multipart", "/no-content"})
  public void selfDelimitedResponseKeepsConnection(String uri) {
    sendRequest(uri);
    rattle();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("keep-alive");
    assertThat(response.headers().get(LegacyHeaderNames.KEEP_ALIVE))
        .isEqualTo("timeout=10, max=123");
    assertThat(ingressChannel.isActive()).isTrue();
  }

  /// A response written while a request without a body is passed on, before its empty
  /// `LastHttpContent`, is no early response: the client sent everything with the head. This is
  /// what a handler answering on the head does, e.g. a fixed response.
  @Test
  public void responseToBodylessRequestHeadKeepsConnection() {
    ingressChannel.writeInbound(
        new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/early-response"));
    rattle();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("keep-alive");
    ingressChannel.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    sendRequest("/empty-length");
    rattle();
    response = ingressChannel.readOutbound();
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("keep-alive");
    assertThat(ingressChannel.isActive()).isTrue();
  }

  /// A `100 Continue` before the body is complete is no early response: it is passed on unchanged
  /// and the final response after the complete request keeps the connection. The test writes the
  /// responses, as [DownstreamHandler] ends the exchange with the `LastHttpContent` of a 1xx.
  @Test
  public void informationalResponseIsNoEarlyResponse() {
    ingressChannel.writeInbound(requestWithBody("/no-response", false));
    rattle();
    ingressChannel.write(
        new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.CONTINUE));
    ingressChannel.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status()).isEqualTo(HttpResponseStatus.CONTINUE);
    assertThat(response.headers().contains(HttpHeaderNames.CONNECTION)).isFalse();
    assertThat((Object) ingressChannel.readOutbound()).isInstanceOf(LastHttpContent.class);
    assertThat(ingressChannel.isActive()).isTrue();
    ingressChannel.writeInbound(new DefaultLastHttpContent(Unpooled.wrappedBuffer(BODY)));
    rattle();
    ingressChannel.writeAndFlush(emptyLengthResponse());
    response = ingressChannel.readOutbound();
    assertThat(response.status().code()).isEqualTo(200);
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("keep-alive");
    assertThat(ingressChannel.isActive()).isTrue();
  }

  /// A 1xx head whose `LastHttpContent` never comes, e.g. the exchange failed in between, does not
  /// hide the final response: it gets the keep-alive decision, here without a length it closes
  /// the connection.
  @Test
  public void finalResponseAfterUnfinishedInformationalResponse() {
    sendRequest("/no-response");
    rattle();
    ingressChannel.writeAndFlush(
        new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.CONTINUE));
    ingressChannel.writeAndFlush(
        new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.BAD_GATEWAY));
    assertThat(((HttpResponse) ingressChannel.readOutbound()).status())
        .isEqualTo(HttpResponseStatus.CONTINUE);
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status()).isEqualTo(HttpResponseStatus.BAD_GATEWAY);
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("close");
    assertThat(ingressChannel.isActive()).isFalse();
  }

  /// On shutdown a connection that is still receiving a request body is not idle: the request is
  /// answered, with `Connection: close`, then the connection is closed.
  @Test
  public void shutdownWhileReceivingBodyClosesAfterResponse() {
    ingressChannel.writeInbound(requestWithBody("/empty-length", false));
    ingressChannel
        .pipeline()
        .fireUserEventTriggered(TrackIngressConnectionsHandler.ShutdownEvent.SHUTDOWN);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    ingressChannel.writeInbound(new DefaultLastHttpContent(Unpooled.wrappedBuffer(BODY)));
    rattle();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status().code()).isEqualTo(200);
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("close");
    assertThat(ingressChannel.isActive()).isFalse();
  }

  /// The shutdown starts after the response headers were sent with keep-alive, the connection is
  /// closed after the response nevertheless.
  @Test
  public void shutdownDuringResponseClosesAfterIt() {
    sendRequest("/no-response");
    rattle();
    ingressChannel.writeAndFlush(
        new DefaultHttpResponse(
            HttpVersion.HTTP_1_1, HttpResponseStatus.OK, emptyLengthResponse().headers().copy()));
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("keep-alive");
    ingressChannel
        .pipeline()
        .fireUserEventTriggered(TrackIngressConnectionsHandler.ShutdownEvent.SHUTDOWN);
    assertThat(ingressChannel.isActive()).isTrue();
    ingressChannel.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
  }

  /// An idle keep-alive connection is closed at once on shutdown
  @Test
  public void shutdownClosesIdleConnection() {
    sendRequest("/empty-length");
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    ingressChannel
        .pipeline()
        .fireUserEventTriggered(TrackIngressConnectionsHandler.ShutdownEvent.SHUTDOWN);
    assertThat(ingressChannel.isActive()).isFalse();
  }

  /// A client that sends the body one byte at a time, each before the receive timeout, gets a 408
  /// when the total body timeout passes: the bytes move the receive timeout but not that deadline.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  public void trickledBodyGetsRequestTimeout(boolean chunked) {
    ingressChannel.writeInbound(requestWithBody("/no-response", chunked, 3));
    // the cap of the body moves the one timer of the connection, it adds none
    assertThat(scheduledTasks()).isEqualTo(1);
    trickle(2);
    assertThat(scheduledTasks()).isEqualTo(1);
    ticker.advance(6, SECONDS);
    rattle();
    // at 24 s, one second before the deadline
    ingressChannel.writeInbound(new DefaultHttpContent(Unpooled.wrappedBuffer(BODY)));
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    assertThat((Object) ingressChannel.readOutbound()).isNull();
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status()).isEqualTo(HttpResponseStatus.REQUEST_TIMEOUT);
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("close");
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_TOTAL)).isEqualTo(1);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_HEAD)).isEqualTo(0);
    assertThat(requestLogCapture.outcomes()).containsExactly(RequestOutcome.REQUEST_TIMEOUT);
    assertOutcomeCount(RequestOutcome.REQUEST_TIMEOUT, 1);
  }

  /// A body completed before the total body timeout ends it, the response timeout follows
  @Test
  public void completeBodyBeforeRequestTimeoutThenResponseTimeout() {
    ingressChannel.writeInbound(requestWithBody("/no-response", false, 2));
    trickle(2);
    // at 18 s the body is complete, the response timeout of 30 s runs until 48 s
    ingressChannel.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);
    assertThat(scheduledTasks()).isEqualTo(1);
    ticker.advance(29, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    assertThat((Object) ingressChannel.readOutbound()).isNull();
    ticker.advance(1, SECONDS);
    rattle();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status()).isEqualTo(HttpResponseStatus.GATEWAY_TIMEOUT);
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat(requestLogCapture.outcomes()).containsExactly(RequestOutcome.UPSTREAM_TIMEOUT);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_TOTAL)).isEqualTo(0);
  }

  /// `receiveBodyTimeoutSeconds` 0 switches the total body timeout off, a body may take any
  /// time as long as each part arrives within the receive timeout
  @Test
  public void requestTimeoutZeroIsOff() {
    useConfig(cfg.toBuilder().receiveBodyTimeoutSeconds(0).build());
    ingressChannel.writeInbound(requestWithBody("/empty-length", true, 12));
    trickle(12);
    assertThat(ingressChannel.isActive()).isTrue();
    assertThat((Object) ingressChannel.readOutbound()).isNull();
    ingressChannel.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);
    rattle();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status()).isEqualTo(HttpResponseStatus.OK);
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("keep-alive");
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_TOTAL)).isEqualTo(0);
  }

  /// A request without a body gets no total body timeout, its incomplete head is bounded by the
  /// receive timeout alone. The total timeout here is shorter than the receive timeout, so it would
  /// fire first.
  @Test
  public void requestWithoutBodyHasNoRequestTimeout() {
    useConfig(cfg.toBuilder().receiveBodyTimeoutSeconds(5).build());
    ingressChannel.writeInbound(
        new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/no-response"));
    ticker.advance(9, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat(((HttpResponse) ingressChannel.readOutbound()).status())
        .isEqualTo(HttpResponseStatus.REQUEST_TIMEOUT);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_HEAD)).isEqualTo(1);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_TOTAL)).isEqualTo(0);
  }

  /// A response that starts before the body is complete ends the total body timeout: the
  /// request is answered, the rest of the body is left to the linger, whose timer is then the only
  /// one, see [#earlyResponseLingersUntilTheClientCloses]
  @Test
  public void earlyResponseEndsRequestTimeout() {
    useHalfClosableChannel();
    ingressChannel.writeInbound(requestWithBody("/early-response", false, 4));
    rattle();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status()).isEqualTo(HttpResponseStatus.OK);
    assertThat(scheduledTasks()).isEqualTo(1);
    // past the deadline of 25 s
    ticker.advance(30, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat((Object) ingressChannel.readOutbound()).isNull();
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_TOTAL)).isEqualTo(0);
    assertThat(timeouts(SanitizeHostHandler.NIL_HOST, LINGER)).isEqualTo(1);
    assertThat(requestLogCapture.outcomes()).doesNotContain(RequestOutcome.REQUEST_TIMEOUT);
  }

  /// A body that stalls gets the receive timeout, which is nearer than the cap of the body, with
  /// the phase of the idle body, not of the head it follows
  @Test
  public void stalledBodyGetsReceiveTimeoutBeforeRequestTimeout() {
    ingressChannel.writeInbound(requestWithBody("/no-response", false, 2));
    trickle(1);
    ticker.advance(9, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat(((HttpResponse) ingressChannel.readOutbound()).status())
        .isEqualTo(HttpResponseStatus.REQUEST_TIMEOUT);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_IDLE)).isEqualTo(1);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_HEAD)).isEqualTo(0);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_TOTAL)).isEqualTo(0);
    assertThat(scheduledTasks()).isZero();
  }

  /// The upstream connect fails while the body is awaited: the client's reads, held during the
  /// connect, are on again, and a body that arrives within the receive timeout ends the exchange
  /// with the 502 of the connect failure, not with a 408 that blames the client. [EmbeddedChannel]
  /// reads on regardless of `autoRead`, so the setting is checked; with the reads left off, as
  /// before 2026-11-29, a real connection never read the body.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  public void failedConnectBeforeTheBodyIsNoReceiveTimeout(boolean chunked) {
    deferConnect = true;
    ingressChannel.writeInbound(requestWithBody("/x", chunked));
    rattle();
    assertThat(ingressChannel.config().isAutoRead()).isFalse();
    ticker.advance(5, SECONDS);
    rattle();
    pendingConnect.setFailure(new ConnectException("Connection refused"));
    rattle();
    assertThat(ingressChannel.config().isAutoRead()).isTrue();
    ticker.advance(4, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    assertThat((Object) ingressChannel.readOutbound()).isNull();
    ingressChannel.writeInbound(new DefaultLastHttpContent(Unpooled.wrappedBuffer(BODY)));
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status().code()).isEqualTo(502);
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("close");
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_IDLE)).isEqualTo(0);
    assertThat(requestLogCapture.outcomes())
        .containsExactly(RequestOutcome.UPSTREAM_CONNECT_FAILED);
    assertOutcomeCount(RequestOutcome.UPSTREAM_CONNECT_FAILED, 1);
    assertOutcomeCount(RequestOutcome.REQUEST_TIMEOUT, 0);
  }

  /// After a failed connect the receive timeout still bounds a client that sends no body
  @Test
  public void failedConnectThenClientStallsGetsReceiveTimeout() {
    deferConnect = true;
    ingressChannel.writeInbound(requestWithBody("/x", false));
    rattle();
    pendingConnect.setFailure(new ConnectException("Connection refused"));
    rattle();
    ticker.advance(9, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat(((HttpResponse) ingressChannel.readOutbound()).status())
        .isEqualTo(HttpResponseStatus.REQUEST_TIMEOUT);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_IDLE)).isEqualTo(1);
    assertOutcomeCount(RequestOutcome.REQUEST_TIMEOUT, 1);
  }

  /// A total body timeout shorter than the receive timeout moves the scheduled timer forward, the
  /// body gets its 408 at the cap, although the receive timeout is not due
  @Test
  public void requestTimeoutShorterThanReceiveTimeout() {
    useConfig(cfg.toBuilder().receiveBodyTimeoutSeconds(5).build());
    ticker.advance(3, SECONDS);
    rattle();
    ingressChannel.writeInbound(requestWithBody("/no-response", true));
    assertThat(scheduledTasks()).isEqualTo(1);
    ticker.advance(4, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat(((HttpResponse) ingressChannel.readOutbound()).status())
        .isEqualTo(HttpResponseStatus.REQUEST_TIMEOUT);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_TOTAL)).isEqualTo(1);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_HEAD)).isEqualTo(0);
  }

  /// The cap and the receive timeout due at the same time: the receive timeout wins and the timeout
  /// is counted once. When the cap was a timer of its own, both ran and both phases were counted.
  @Test
  public void requestTimeoutAndReceiveTimeoutDueTogether() {
    useConfig(cfg.toBuilder().receiveBodyTimeoutSeconds(10).build());
    ingressChannel.writeInbound(requestWithBody("/no-response", false, 2));
    ticker.advance(10, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_IDLE)).isEqualTo(1);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_TOTAL)).isEqualTo(0);
  }

  /// A slow client: the 408 of a stalled body is still being written when the upstream, which got
  /// the head and a part of the body, answers. The upstream is dropped before the 408 is written,
  /// so its response does not follow the 408 on the wire, for the idle and for the total body
  /// timeout. The connection is closed once the 408 is written.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  public void upstreamResponseDuringThe408WriteIsNotForwarded(boolean total) {
    HeldWrites held = startStalledBody();
    if (total) {
      trickle(2);
      ticker.advance(6, SECONDS);
      rattle();
      ingressChannel.writeInbound(new DefaultHttpContent(Unpooled.wrappedBuffer(BODY)));
      ticker.advance(1, SECONDS);
    } else {
      ticker.advance(10, SECONDS);
    }
    rattle();
    assertThat(held.promises).hasSize(1);
    boolean upstreamOpenDuringThe408 = upstreamChannel.isOpen();
    upstreamChannel.pipeline().fireChannelRead(emptyLengthResponse());
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    held.complete();
    rattle();
    assertOnlyResponse(HttpResponseStatus.REQUEST_TIMEOUT);
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat(upstreamOpenDuringThe408).isFalse();
    String phase = total ? RECEIVE_BODY_TOTAL : RECEIVE_BODY_IDLE;
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, phase)).isEqualTo(1);
    assertThat(
            timeouts(
                SanitizeHostHandler.MISSING_HOST, total ? RECEIVE_BODY_IDLE : RECEIVE_BODY_TOTAL))
        .isEqualTo(0);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, SEND_BODY_IDLE)).isEqualTo(0);
    assertThat(requestLogCapture.outcomes()).containsExactly(RequestOutcome.REQUEST_TIMEOUT);
    assertOutcomeCount(RequestOutcome.REQUEST_TIMEOUT, 1);
    assertThat(scheduledTasks()).isZero();
  }

  /// Before the site of the first request is selected the pipeline has no [DownstreamHandler]
  /// (`SiteSelector` adds it per request), so the 408 of a connection that sends no request is
  /// written by [IngressTimeoutHandler] itself
  @Test
  public void requestTimeoutWithoutDownstreamHandler() {
    ingressChannel.close();
    ingressChannel =
        EmbeddedChannel.builder()
            .ticker(ticker)
            .handlers(
                TestTls.HANDLER,
                new RequestLoggingHandler(proxyMetrics, requestLog),
                new IngressTimeoutHandler(cfg, proxyMetrics),
                new ExceptionHandler(proxyMetrics))
            .build();
    ticker.advance(10, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    assertOnlyResponse(HttpResponseStatus.REQUEST_TIMEOUT);
    assertThat(timeouts(SanitizeHostHandler.NIL_HOST, RECEIVE_HEAD)).isEqualTo(1);
    assertThat(scheduledTasks()).isZero();
  }

  /// A 408 that a client does not read is bounded by the send timeout like any response: the
  /// connection is closed after it, counted as a send timeout, and the outcome stays the 408's
  @Test
  public void unread408IsBoundedBySendTimeout() {
    HeldWrites held = startStalledBody();
    ticker.advance(10, SECONDS);
    rattle();
    assertThat(held.promises).hasSize(1);
    ticker.advance(19, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    assertOnlyResponse(HttpResponseStatus.REQUEST_TIMEOUT);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_IDLE)).isEqualTo(1);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, SEND_BODY_IDLE)).isEqualTo(1);
    assertThat(requestLogCapture.outcomes()).containsExactly(RequestOutcome.REQUEST_TIMEOUT);
    assertOutcomeCount(RequestOutcome.REQUEST_TIMEOUT, 1);
    assertThat(scheduledTasks()).isZero();
    held.complete();
  }

  /// Holds the writes of the client and sends the head and one part of a chunked body, so the
  /// upstream is connected and got the head. The upstream forwards its responses to the client
  /// as [ForwardHandler] does in production.
  private HeldWrites startStalledBody() {
    HeldWrites held = new HeldWrites();
    ingressChannel.pipeline().addFirst(held);
    ingressChannel.writeInbound(requestWithBody("/no-response", true));
    rattle();
    ingressChannel.writeInbound(new DefaultHttpContent(Unpooled.wrappedBuffer(BODY)));
    rattle();
    assertThat(upstreamChannel.isOpen()).isTrue();
    upstreamChannel
        .pipeline()
        .addLast(new ForwardHandler(ingressChannel, proxyMetrics, "upstream"));
    return held;
  }

  /// Reads the outbound messages of the client: exactly one response, with `Connection: close`
  private void assertOnlyResponse(HttpResponseStatus status) {
    List<HttpResponse> responses = new ArrayList<>();
    for (Object msg; (msg = ingressChannel.readOutbound()) != null; ) {
      if (msg instanceof HttpResponse response) {
        responses.add(response);
      }
      ReferenceCountUtil.release(msg);
    }
    assertThat(responses).extracting(HttpResponse::status).containsExactly(status);
    assertThat(responses.get(0).headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("close");
  }

  /// Passes every write on but completes its promise only in [#complete()], like a client that
  /// reads slowly: the bytes are queued, the write is not done yet
  static class HeldWrites extends ChannelOutboundHandlerAdapter {

    final List<ChannelPromise> promises = new ArrayList<>();
    private ChannelHandlerContext ctx;

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
      this.ctx = ctx;
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
      promises.add(promise);
      ctx.write(msg);
    }

    /// Completes the held writes in their order, within a flush of the channel as writes to a
    /// socket do
    void complete() {
      List<ChannelPromise> held = List.copyOf(promises);
      promises.clear();
      ChannelPromise flushed = ctx.newPromise();
      flushed.addListener(future -> held.forEach(ChannelPromise::trySuccess));
      ctx.writeAndFlush(Unpooled.EMPTY_BUFFER, flushed);
    }
  }

  /// Sends `/1`, which the upstream answers with keep-alive, and keeps the write of its response
  /// pending, as for a client that reads slowly. A head read in that window starts the next
  /// exchange, see [RequestLoggingHandler].
  private void firstResponseWritePending() {
    heldWrites.holding = true;
    sendRequest("/empty-length");
    rattle();
    heldWrites.holding = false;
    HttpResponse response = readResponse();
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("keep-alive");
  }

  /// The pending write of `/1` completes after `/2` arrived: `/2` keeps its response timeout, the
  /// completion does not make the connection idle with the receive timeout of the next head
  @Test
  public void pendingLastWriteKeepsTheResponseTimeoutOfTheNextRequest() {
    firstResponseWritePending();
    sendRequest("/no-response");
    heldWrites.succeed();
    rattle();
    ticker.advance(15, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    assertThat((Object) readResponse()).isNull();
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_HEAD)).isZero();
    ingressChannel.writeAndFlush(emptyLengthResponse());
    HttpResponse response = readResponse();
    assertThat(response.status().code()).isEqualTo(200);
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("keep-alive");
    assertThat(ingressChannel.isActive()).isTrue();
    assertThat(requestLogCapture.outcomes())
        .containsExactly(RequestOutcome.COMPLETED, RequestOutcome.COMPLETED);
  }

  /// [#pendingLastWriteKeepsTheResponseTimeoutOfTheNextRequest]: an upstream that does not answer
  /// `/2` still gets the 504 of the response timeout, not a 408
  @Test
  public void pendingLastWriteThenResponseTimeoutOfTheNextRequest() {
    firstResponseWritePending();
    sendRequest("/no-response");
    heldWrites.succeed();
    ticker.advance(29, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    ticker.advance(1, SECONDS);
    rattle();
    HttpResponse response = readResponse();
    assertThat(response.status()).isEqualTo(HttpResponseStatus.GATEWAY_TIMEOUT);
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_HEAD)).isZero();
    assertThat(requestLogCapture.outcomes())
        .containsExactly(RequestOutcome.COMPLETED, RequestOutcome.UPSTREAM_TIMEOUT);
  }

  /// A shutdown while `/2` waits for its upstream does not close the connection as if it was
  /// idle, `/2` is answered with `Connection: close` first
  @Test
  public void pendingLastWriteThenShutdownWhileTheNextRequestWaits() {
    firstResponseWritePending();
    sendRequest("/no-response");
    heldWrites.succeed();
    rattle();
    ingressChannel
        .pipeline()
        .fireUserEventTriggered(TrackIngressConnectionsHandler.ShutdownEvent.SHUTDOWN);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    ingressChannel.writeAndFlush(emptyLengthResponse());
    HttpResponse response = readResponse();
    assertThat(response.status().code()).isEqualTo(200);
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("close");
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
  }

  /// `/2` has a body whose head arrived before the pending write of `/1` completed: the
  /// completion is no early response of `/2`, the connection stays open after its response
  @Test
  public void pendingLastWriteIsNoEarlyResponseOfTheNextRequest() {
    firstResponseWritePending();
    ingressChannel.writeInbound(requestWithBody("/empty-length", false));
    heldWrites.succeed();
    rattle();
    ingressChannel.writeInbound(new DefaultLastHttpContent(Unpooled.wrappedBuffer(BODY)));
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    HttpResponse response = readResponse();
    assertThat(response.status().code()).isEqualTo(200);
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("keep-alive");
    assertThat(ingressChannel.isActive()).isTrue();
    assertThat(upstreamConnects).isEqualTo(2);
  }

  /// The body of `/2` stalls: the receive timeout of the body applies, not the send timeout of
  /// `/1`, also while the write of `/1` is still pending
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  public void stalledBodyAfterPendingLastWriteGetsReceiveTimeout(boolean completeFirstWrite) {
    firstResponseWritePending();
    ingressChannel.writeInbound(requestWithBody("/no-response", false, 2));
    if (completeFirstWrite) {
      heldWrites.succeed();
    }
    rattle();
    ticker.advance(9, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    HttpResponse response = readResponse();
    assertThat(response.status()).isEqualTo(HttpResponseStatus.REQUEST_TIMEOUT);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_IDLE)).isEqualTo(1);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, LINGER)).isZero();
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, SEND_BODY_IDLE)).isZero();
  }

  /// `/1` does not allow keep-alive: a head read while its last write is pending is not passed
  /// on, its messages are released, and the connection closes when the write completes. With the
  /// request log, [RequestLoggingHandler] drops it and logs only `/1`; without it,
  /// [IngressTimeoutHandler] drops it on its own.
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  public void requestAfterPendingLastWriteWithoutKeepAliveIsDropped(boolean withRequestLog) {
    if (!withRequestLog) {
      ingressChannel.pipeline().remove(RequestLoggingHandler.class);
    }
    HttpRequest first =
        new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/empty-length");
    first.headers().set(HttpHeaderNames.CONNECTION, "close");
    heldWrites.holding = true;
    ingressChannel.writeInbound(first, LastHttpContent.EMPTY_LAST_CONTENT);
    rattle();
    heldWrites.holding = false;
    HttpResponse response = readResponse();
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("close");
    assertThat(ingressChannel.isActive()).isTrue();
    LastHttpContent body = new DefaultLastHttpContent(Unpooled.copiedBuffer(BODY));
    ingressChannel.writeInbound(requestWithBody("/empty-length", false), body);
    rattle();
    assertThat(upstreamConnects).isEqualTo(1);
    assertThat(body.refCnt()).isZero();
    assertThat((Object) readResponse()).isNull();
    heldWrites.succeed();
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat((Object) readResponse()).isNull();
    assertThat(proxyMetrics.ingressTimeoutCounter.collect().getDataPoints()).isEmpty();
    if (withRequestLog) {
      assertOnlyFirstRequestLogged("/empty-length", RequestOutcome.COMPLETED);
    }
  }

  /// The ways the response to `/1` closes the connection, see
  /// [#requestAfterClosingResponseIsNotLogged]
  enum ClosingResponse {
    /// the request has `Connection: close`
    REQUEST_CLOSE,
    /// an HTTP/1.0 request without `Connection: keep-alive`
    HTTP_1_0,
    /// the upstream response has no defined length
    UNKNOWN_LENGTH,
    /// the shutdown starts before the response head, which gets `Connection: close`
    SHUTDOWN_BEFORE_HEAD,
    /// the shutdown starts after the response head was written with keep-alive
    SHUTDOWN_DURING_RESPONSE
  }

  static Stream<Arguments> closingResponses() {
    return Stream.of(ClosingResponse.values())
        .flatMap(closing -> Stream.of(Arguments.of(closing, false), Arguments.of(closing, true)));
  }

  /// A request read after the last content of a response that closes the connection was
  /// written, while that write is pending (a slow reader), is never processed: it is neither
  /// forwarded nor logged nor counted, its messages are released, and `/1` is logged once with
  /// the result of its write when the write completes. RFC 9112 section 9.6: a server that sends
  /// `close` must not process further requests on the connection.
  @ParameterizedTest
  @MethodSource("closingResponses")
  public void requestAfterClosingResponseIsNotLogged(ClosingResponse closing, boolean post) {
    String uri = writeClosingResponsePending(closing);
    LastHttpContent body = sendSecondRequest(post);
    rattle();
    assertThat(upstreamConnects).isEqualTo(1);
    assertThat(body.refCnt()).isZero();
    assertThat((Object) readResponse()).isNull();
    assertThat(ingressChannel.isActive()).isTrue();
    heldWrites.succeed();
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat((Object) readResponse()).isNull();
    assertThat(proxyMetrics.ingressTimeoutCounter.collect().getDataPoints()).isEmpty();
    assertOnlyFirstRequestLogged(uri, RequestOutcome.COMPLETED);
    assertThat(requestLogCapture.lines().get(0)).contains(" 200 ");
  }

  /// The write of `/1` fails after the dropped request was read: `/1` is logged once, as aborted
  /// by the client, with the real result of its write
  @Test
  public void failedWriteAfterDroppedRequestIsLoggedAsAborted() {
    String uri = writeClosingResponsePending(ClosingResponse.REQUEST_CLOSE);
    LastHttpContent body = sendSecondRequest(true);
    rattle();
    assertThat(body.refCnt()).isZero();
    heldWrites.fail(new ClosedChannelException());
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    assertOnlyFirstRequestLogged(uri, RequestOutcome.CLIENT_ABORTED);
    assertThat(requestLogCapture.lines().get(0)).contains(" 499 ");
  }

  /// Sends `/1` with a response that closes the connection as `closing` says, and holds the write
  /// of its last content; the response head was read
  ///
  /// @return the URI of `/1`
  private String writeClosingResponsePending(ClosingResponse closing) {
    String uri = closing == ClosingResponse.UNKNOWN_LENGTH ? "/unknown-length" : "/empty-length";
    switch (closing) {
      case REQUEST_CLOSE, HTTP_1_0, UNKNOWN_LENGTH -> {
        HttpVersion version =
            closing == ClosingResponse.HTTP_1_0 ? HttpVersion.HTTP_1_0 : HttpVersion.HTTP_1_1;
        HttpRequest first = new DefaultHttpRequest(version, HttpMethod.GET, uri);
        if (closing == ClosingResponse.REQUEST_CLOSE) {
          first.headers().set(HttpHeaderNames.CONNECTION, "close");
        }
        heldWrites.holding = true;
        ingressChannel.writeInbound(first, LastHttpContent.EMPTY_LAST_CONTENT);
        rattle();
      }
      case SHUTDOWN_BEFORE_HEAD -> {
        uri = "/no-response";
        sendRequest(uri);
        rattle();
        ingressChannel
            .pipeline()
            .fireUserEventTriggered(TrackIngressConnectionsHandler.ShutdownEvent.SHUTDOWN);
        heldWrites.holding = true;
        ingressChannel.writeAndFlush(emptyLengthResponse());
      }
      case SHUTDOWN_DURING_RESPONSE -> {
        uri = "/no-response";
        sendRequest(uri);
        rattle();
        ingressChannel.writeAndFlush(
            new DefaultHttpResponse(
                HttpVersion.HTTP_1_1,
                HttpResponseStatus.OK,
                emptyLengthResponse().headers().copy()));
        ingressChannel
            .pipeline()
            .fireUserEventTriggered(TrackIngressConnectionsHandler.ShutdownEvent.SHUTDOWN);
        heldWrites.holding = true;
        ingressChannel.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
      }
    }
    heldWrites.holding = false;
    HttpResponse response = readResponse();
    assertThat(response.status().code()).isEqualTo(200);
    if (closing == ClosingResponse.SHUTDOWN_DURING_RESPONSE) {
      assertThat(HttpUtil.isKeepAlive(response)).isTrue();
      assertThat((Object) ingressChannel.readOutbound()).isInstanceOf(LastHttpContent.class);
    } else {
      assertThat(HttpUtil.isKeepAlive(response)).isFalse();
    }
    assertThat(ingressChannel.isActive()).isTrue();
    return uri;
  }

  /// Sends `/2` while the last write of `/1` is pending, a `GET` or a `POST` with a body
  ///
  /// @return the last content sent, whose reference count shows that it was released
  private LastHttpContent sendSecondRequest(boolean post) {
    LastHttpContent body =
        new DefaultLastHttpContent(post ? Unpooled.copiedBuffer(BODY) : Unpooled.buffer(0));
    HttpRequest second =
        post
            ? requestWithBody("/2", false)
            : new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/2");
    ingressChannel.writeInbound(second, body);
    return body;
  }

  /// Only `/1` is logged and counted, with `outcome`, and nothing stays in flight
  private void assertOnlyFirstRequestLogged(String uri, RequestOutcome outcome) {
    assertThat(requestLogCapture.lines()).hasSize(1);
    assertThat(requestLogCapture.lines().get(0)).contains(" " + uri + " HTTP/");
    assertThat(requestLogCapture.outcomes()).containsExactly(outcome);
    String ingress = SanitizeHostHandler.MISSING_HOST;
    assertThat(proxyMetrics.ingressRequestsStarted.labelValues(ingress).get()).isEqualTo(1);
    assertThat(proxyMetrics.ingressRequestsInFlight()).isZero();
    assertThat(proxyMetrics.upstreamRequestsInFlight().values()).allMatch(count -> count == 0);
    assertThat(proxyMetrics.requestLogErrorCounter.get()).isZero();
  }

  /// The next response written to the client, skipping the empty buffers that
  /// [FlowAndExceptionTest.HeldWrites] writes to complete held writes; `null` if there is none
  private HttpResponse readResponse() {
    Object msg;
    do {
      msg = ingressChannel.readOutbound();
    } while (msg instanceof ByteBuf buffer && buffer.readableBytes() == 0);
    return (HttpResponse) msg;
  }

  /// The total body timeout is 300 s by default, `0` switches it off, and a negative value is
  /// rejected
  @Test
  public void receiveBodyTimeoutDefault300AndNegativeRejected() {
    assertThat(ConnectionConfig.DEFAULT.receiveBodyTimeoutSeconds()).isEqualTo(300);
    assertThat(cfg.toBuilder().receiveBodyTimeoutSeconds(0).build().receiveBodyTimeoutSeconds())
        .isZero();
    assertThatIllegalArgumentException()
        .isThrownBy(() -> cfg.toBuilder().receiveBodyTimeoutSeconds(-1).build())
        .withMessageContaining("receiveBodyTimeoutSeconds");
  }

  /// The total body timeout is on by default: a configuration loaded from YAML without the key
  /// ends a chunked body that arrives at 1000 bytes/s, above the minimum rate and never idle, 300 s
  /// after the head. The one timer of the connection stays the only scheduled task.
  @Test
  public void trickledBodyGetsTotalTimeoutByDefault() {
    useConfig(Main.parseConfig("listen:\n  connection: {}\n").listen().connection());
    ingressChannel.writeInbound(requestWithBody("/no-response", true));
    for (int i = 0; i < 299; i++) {
      ticker.advance(1, SECONDS);
      rattle();
      ingressChannel.writeInbound(new DefaultHttpContent(Unpooled.wrappedBuffer(new byte[1000])));
      assertThat(scheduledTasks()).isEqualTo(1);
    }
    assertThat(ingressChannel.isActive()).isTrue();
    assertThat((Object) ingressChannel.readOutbound()).isNull();
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status()).isEqualTo(HttpResponseStatus.REQUEST_TIMEOUT);
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("close");
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_TOTAL)).isEqualTo(1);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_RATE)).isEqualTo(0);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_IDLE)).isEqualTo(0);
    assertThat(requestLogCapture.outcomes()).containsExactly(RequestOutcome.REQUEST_TIMEOUT);
  }

  /// The minimum body rate is on by default: a configuration loaded from YAML without its keys
  /// gives a body of 10000 bytes, sent at once after the head, 20 s grace plus 20 s at 500
  /// bytes/s. The receive timeout is raised, so the idle body timeout does not come first.
  @Test
  public void slowBodyGetsRateTimeoutByDefault() {
    useConfig(
        Main.parseConfig("listen:\n  connection:\n    receiveTimeoutSeconds: 60\n")
            .listen()
            .connection());
    ingressChannel.writeInbound(requestWithBody("/no-response", false, 20000));
    ingressChannel.writeInbound(new DefaultHttpContent(Unpooled.wrappedBuffer(new byte[10000])));
    assertThat(scheduledTasks()).isEqualTo(1);
    ticker.advance(39, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    assertThat((Object) ingressChannel.readOutbound()).isNull();
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status()).isEqualTo(HttpResponseStatus.REQUEST_TIMEOUT);
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("close");
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_RATE)).isEqualTo(1);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_IDLE)).isEqualTo(0);
    assertThat(requestLogCapture.outcomes()).containsExactly(RequestOutcome.REQUEST_TIMEOUT);
    assertOutcomeCount(RequestOutcome.REQUEST_TIMEOUT, 1);
  }

  /// The connection configuration with the minimum body rate of the defaults, 500 bytes/s after
  /// 20 s, and a receive timeout of 60 s
  private ConnectionConfig rateConfig(int receiveBodyTimeoutSeconds) {
    return cfg.toBuilder()
        .receiveTimeoutSeconds(60)
        .receiveBodyTimeoutSeconds(receiveBodyTimeoutSeconds)
        .minReceiveBodyBytesPerSecond(500)
        .receiveBodyGraceSeconds(20)
        .build();
  }

  /// A body at 1000 bytes/s, above the minimum rate, completes. Its parts only count bytes, the
  /// one timer of the connection stays the only scheduled task.
  @Test
  public void bodyAboveTheRateCompletes() {
    useConfig(rateConfig(0));
    ingressChannel.writeInbound(requestWithBody("/empty-length", true));
    for (int i = 0; i < 60; i++) {
      ticker.advance(1, SECONDS);
      rattle();
      ingressChannel.writeInbound(new DefaultHttpContent(Unpooled.wrappedBuffer(new byte[1000])));
      assertThat(scheduledTasks()).isEqualTo(1);
    }
    ingressChannel.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);
    rattle();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status()).isEqualTo(HttpResponseStatus.OK);
    assertThat(ingressChannel.isActive()).isTrue();
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_RATE)).isEqualTo(0);
  }

  /// A body at 400 bytes/s, below the minimum rate: the deadline moves with every part, 20 s plus
  /// 0.8 s per second, so the timer reschedules itself until the body falls behind at 96 s, where
  /// the 38000 bytes received until 95 s are due. A total longer than that does not interfere.
  @Test
  public void bodyBelowTheRateFallsBehind() {
    useConfig(rateConfig(200));
    ingressChannel.writeInbound(requestWithBody("/no-response", true));
    for (int i = 0; i < 95; i++) {
      ticker.advance(1, SECONDS);
      rattle();
      assertThat(ingressChannel.isActive()).isTrue();
      ingressChannel.writeInbound(new DefaultHttpContent(Unpooled.wrappedBuffer(new byte[400])));
    }
    assertThat(scheduledTasks()).isEqualTo(1);
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat(((HttpResponse) ingressChannel.readOutbound()).status())
        .isEqualTo(HttpResponseStatus.REQUEST_TIMEOUT);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_RATE)).isEqualTo(1);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_TOTAL)).isEqualTo(0);
  }

  /// A total body timeout below the rate deadline fires first, with its own phase
  @Test
  public void totalBeforeTheRateDeadline() {
    useConfig(rateConfig(25));
    ingressChannel.writeInbound(requestWithBody("/no-response", false, 20000));
    ingressChannel.writeInbound(new DefaultHttpContent(Unpooled.wrappedBuffer(new byte[10000])));
    ticker.advance(24, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_TOTAL)).isEqualTo(1);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_RATE)).isEqualTo(0);
  }

  /// The total and the rate deadline due at the same time: the total wins, counted once
  @Test
  public void totalAndRateDueTogether() {
    useConfig(rateConfig(20));
    ingressChannel.writeInbound(requestWithBody("/no-response", true));
    ticker.advance(20, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_TOTAL)).isEqualTo(1);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_RATE)).isEqualTo(0);
  }

  /// `minReceiveBodyBytesPerSecond` 0 switches the rate off: a body without a byte gets the idle
  /// body timeout at 60 s, not the rate deadline at the end of the grace time
  @Test
  public void rateZeroIsOff() {
    useConfig(rateConfig(0).toBuilder().minReceiveBodyBytesPerSecond(0).build());
    ingressChannel.writeInbound(requestWithBody("/no-response", true));
    ticker.advance(59, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_IDLE)).isEqualTo(1);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_RATE)).isEqualTo(0);
  }

  /// A request without a body gets no rate deadline, the head alone is bounded by the receive
  /// timeout
  @Test
  public void requestWithoutBodyHasNoRateDeadline() {
    useConfig(rateConfig(0));
    ingressChannel.writeInbound(
        new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/no-response"));
    ticker.advance(59, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_RATE)).isEqualTo(0);
  }

  /// An upstream that does not take the body fast enough holds the client's reads, see
  /// [ForwardHandler#channelWritabilityChanged]. That time is the edge's, not the client's: the
  /// rate deadline, 20 s grace plus 10 s for the 5000 bytes received, stands still during the
  /// pause and moves later by its 35 s, the idle timeout of 60 s does not pass either. Once the
  /// upstream takes the body, the rest at 1000 bytes/s completes. Review of the
  /// `minimum-receive-body-rate` turn: before, the client got a `receive_body_rate` 408 at 30 s.
  @Test
  public void upstreamBackpressureDoesNotCountAgainstTheRate() {
    startUploadToBlockedUpstream();
    ticker.advance(35, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    assertThat((Object) ingressChannel.readOutbound()).isNull();
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_RATE)).isEqualTo(0);
    upstreamFlushBlocker.release(upstreamChannel);
    rattle();
    assertThat(ingressChannel.config().isAutoRead()).isTrue();
    for (int i = 0; i < 15; i++) {
      ticker.advance(1, SECONDS);
      rattle();
      assertThat(ingressChannel.isActive()).isTrue();
      ingressChannel.writeInbound(new DefaultHttpContent(Unpooled.wrappedBuffer(new byte[1000])));
      rattle();
    }
    ingressChannel.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);
    rattle();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status()).isEqualTo(HttpResponseStatus.OK);
    assertThat(ingressChannel.isActive()).isTrue();
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_RATE)).isEqualTo(0);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_IDLE)).isEqualTo(0);
    assertThat(requestLogCapture.outcomes()).doesNotContain(RequestOutcome.REQUEST_TIMEOUT);
    assertThat(scheduledTasks()).isEqualTo(1);
    upstreamChannel.finishAndReleaseAll();
  }

  /// The pause is credited once: after a pause of 35 s a client that sends 10 bytes/s, below the
  /// rate, is due at 20 s grace + 35 s pause + 10 s for the 5000 bytes + 0.02 s per second sent,
  /// so it is still open at 65 s and gets the `receive_body_rate` 408 before 66 s
  @Test
  public void slowClientAfterBackpressureGetsTheRateTimeout() {
    startUploadToBlockedUpstream();
    ticker.advance(35, SECONDS);
    rattle();
    upstreamFlushBlocker.release(upstreamChannel);
    rattle();
    for (int i = 0; i < 30; i++) {
      ticker.advance(1, SECONDS);
      rattle();
      assertThat(ingressChannel.isActive()).isTrue();
      ingressChannel.writeInbound(new DefaultHttpContent(Unpooled.wrappedBuffer(new byte[10])));
    }
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat(((HttpResponse) ingressChannel.readOutbound()).status())
        .isEqualTo(HttpResponseStatus.REQUEST_TIMEOUT);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_RATE)).isEqualTo(1);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_IDLE)).isEqualTo(0);
    upstreamChannel.finishAndReleaseAll();
  }

  /// The idle receive timeout still runs during the pause: an upstream that holds the client's
  /// reads for 60 s ends the exchange with `receive_body_idle`, not with the rate
  @Test
  public void idleTimeoutRunsOnDuringBackpressure() {
    startUploadToBlockedUpstream();
    ticker.advance(59, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_IDLE)).isEqualTo(1);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_RATE)).isEqualTo(0);
    upstreamChannel.finishAndReleaseAll();
  }

  /// A response that ends while the client reads are paused resumes them, the pause ends with
  /// the exchange and the next request on the connection has no pause to credit
  @Test
  public void responseDuringBackpressureEndsThePause() {
    startUploadToBlockedUpstream();
    upstreamChannel.writeInbound(emptyLengthResponse());
    rattle();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status()).isEqualTo(HttpResponseStatus.OK);
    assertThat(ingressChannel.config().isAutoRead()).isTrue();
    upstreamChannel.finishAndReleaseAll();
  }

  /// A request with a body to an upstream on [ForwardHandler] whose flushes are held, a body
  /// part of 5000 bytes makes it unwritable, which pauses the client reads. Rate configuration
  /// [#rateConfig] without a total.
  private void startUploadToBlockedUpstream() {
    useConfig(rateConfig(0));
    upstreamFlushBlocker = new FlowAndExceptionTest.FlushBlocker();
    ingressChannel.writeInbound(requestWithBody("/empty-length", false, 20000));
    rattle();
    upstreamChannel.config().setWriteBufferWaterMark(new WriteBufferWaterMark(1000, 2000));
    upstreamFlushBlocker.blocked = true;
    ingressChannel.writeInbound(new DefaultHttpContent(Unpooled.wrappedBuffer(new byte[5000])));
    rattle();
    assertThat(upstreamChannel.isWritable()).isFalse();
    assertThat(ingressChannel.config().isAutoRead()).isFalse();
  }

  /// The wait for the upstream connect holds the client's reads too, see [DownstreamHandler]: a
  /// connect that takes 25 s, past the 20 s grace, is no rate timeout, the deadline moves to 45 s
  /// and is due there, without a further byte of the body
  @Test
  public void upstreamConnectDoesNotCountAgainstTheRate() {
    useConfig(rateConfig(0));
    deferConnect = true;
    ingressChannel.writeInbound(requestWithBody("/no-response", false, 1000));
    assertThat(ingressChannel.config().isAutoRead()).isFalse();
    ticker.advance(25, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_RATE)).isEqualTo(0);
    pendingConnect.setSuccess(upstreamChannel(ingressChannel));
    rattle();
    assertThat(ingressChannel.config().isAutoRead()).isTrue();
    ticker.advance(19, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_RATE)).isEqualTo(1);
  }

  /// A failed upstream connect ends the connect pause too, see [DownstreamHandler]: the connect
  /// fails after 5 s, the rate deadline moves by those 5 s to 25 s plus 0.02 s per second for a
  /// body at 10 bytes/s, below the rate, so the client is still open at 25 s and gets the
  /// `receive_body_rate` 408 before 26 s, each part within the idle receive timeout. Review of
  /// the `exclude-read-pauses-from-body-rate` turn: before, the pause held on after the failure
  /// and the rate deadline was never due, the body was bounded by the idle timeout only.
  @Test
  public void failedUpstreamConnectEndsTheRatePause() {
    useConfig(rateConfig(0));
    deferConnect = true;
    ingressChannel.writeInbound(requestWithBody("/no-response", false, 20000));
    ticker.advance(5, SECONDS);
    rattle();
    pendingConnect.setFailure(new ConnectException("refused"));
    rattle();
    for (int i = 0; i < 20; i++) {
      ticker.advance(1, SECONDS);
      rattle();
      assertThat(ingressChannel.isActive()).isTrue();
      ingressChannel.writeInbound(new DefaultHttpContent(Unpooled.wrappedBuffer(new byte[10])));
    }
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat(((HttpResponse) ingressChannel.readOutbound()).status())
        .isEqualTo(HttpResponseStatus.REQUEST_TIMEOUT);
    assertThat((Object) ingressChannel.readOutbound()).isNull();
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_RATE)).isEqualTo(1);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_IDLE)).isEqualTo(0);
    assertOutcomeCount(RequestOutcome.REQUEST_TIMEOUT, 1);
  }

  /// A body sent fast enough after a failed upstream connect still ends with the 502 of the
  /// connect failure once it is complete, no rate timeout
  @Test
  public void failedUpstreamConnectWithBodyInTimeIsAnswered() {
    useConfig(rateConfig(0));
    deferConnect = true;
    ingressChannel.writeInbound(requestWithBody("/no-response", false, 2000));
    ticker.advance(5, SECONDS);
    rattle();
    pendingConnect.setFailure(new ConnectException("refused"));
    rattle();
    for (int i = 0; i < 2; i++) {
      ticker.advance(1, SECONDS);
      rattle();
      ingressChannel.writeInbound(new DefaultHttpContent(Unpooled.wrappedBuffer(new byte[1000])));
    }
    ingressChannel.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);
    rattle();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status().code()).isEqualTo(502);
    assertThat(response.status().reasonPhrase()).isEqualTo("Upstream connection problem");
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("close");
    assertThat((Object) ingressChannel.readOutbound()).isNull();
    assertThat(ingressChannel.isActive()).isFalse();
    assertOutcomeCount(RequestOutcome.UPSTREAM_CONNECT_FAILED, 1);
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_RATE)).isEqualTo(0);
  }

  /// The tasks scheduled on the event loop of the ingress channel, which only the timer of
  /// [IngressTimeoutHandler] uses in this pipeline. A cancelled task is removed from the queue at
  /// once, since the test runs on the event loop. Netty offers no public count, so it is read by
  /// reflection.
  private int scheduledTasks() {
    try {
      Field queue = AbstractScheduledEventExecutor.class.getDeclaredField("scheduledTaskQueue");
      queue.setAccessible(true);
      Collection<?> tasks = (Collection<?>) queue.get(ingressChannel.eventLoop());
      return tasks == null ? 0 : tasks.size();
    } catch (ReflectiveOperationException ex) {
      throw new AssertionError(ex);
    }
  }

  /// Sends the given number of body bytes, one every 9 s, within the receive timeout of 10 s
  private void trickle(int bytes) {
    for (int i = 0; i < bytes; i++) {
      ticker.advance(9, SECONDS);
      rattle();
      ingressChannel.writeInbound(new DefaultHttpContent(Unpooled.wrappedBuffer(BODY)));
      rattle();
    }
  }

  private static final byte[] BODY = {1};

  /// A request announcing a body of the given length, which the test sends separately
  private static HttpRequest requestWithBody(String uri, boolean chunked, int length) {
    HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, uri);
    if (chunked) {
      HttpUtil.setTransferEncodingChunked(request, true);
    } else {
      HttpUtil.setContentLength(request, length);
    }
    return request;
  }

  /// A request whose body of [#BODY] the test sends separately
  private static HttpRequest requestWithBody(String uri, boolean chunked) {
    return requestWithBody(uri, chunked, BODY.length);
  }

  private static FullHttpResponse emptyLengthResponse() {
    FullHttpResponse response =
        new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
    HttpUtil.setContentLength(response, 0);
    return response;
  }

  private void sendRequest(String uri) {
    assertThat(ingressChannel.isActive()).isTrue();
    ingressChannel.writeInbound(new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, uri));
    if (ingressChannel.isActive()) {
      ingressChannel.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);
    }
  }

  /// If upstream is connected it might put tasks in the into ingress again
  private void rattle() {
    if (upstreamChannel != null) {
      while (ingressChannel.hasPendingTasks() || upstreamChannel.hasPendingTasks()) {
        ingressChannel.runPendingTasks();
        upstreamChannel.runPendingTasks();
      }
    } else {
      ingressChannel.runPendingTasks();
    }
  }

  Channel upstreamChannel(Channel ingressChannel) {
    ChannelHandler responder = responder(ingressChannel);
    return upstreamChannel =
        EmbeddedChannel.builder()
            .ticker(ticker)
            .handlers(
                upstreamFlushBlocker == null
                    ? new ChannelHandler[] {responder}
                    : new ChannelHandler[] {
                      upstreamFlushBlocker,
                      responder,
                      new ForwardHandler(ingressChannel, proxyMetrics, "upstream")
                    })
            .build();
  }

  /// The upstream's answer to a request, see [#upstreamChannel]
  private static ChannelHandler responder(Channel ingressChannel) {
    return new ChannelOutboundHandlerAdapter() {
      String uri;

      /// Answers when the request is complete, like a real upstream, or at once for
      /// an early response. The URI selects the response.
      @Override
      public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise)
          throws Exception {
        if (msg instanceof HttpRequest request) {
          uri = request.uri();
          if (uri.contains("early")) {
            respond(ingressChannel);
          }
        }
        if (msg instanceof LastHttpContent
            && !uri.contains("no-response")
            && !uri.contains("early")) {
          respond(ingressChannel);
        }
        super.write(ctx, msg, promise);
      }

      void respond(Channel ingressChannel) {
        FullHttpResponse response =
            new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1,
                uri.contains("no-content") ? HttpResponseStatus.NO_CONTENT : HttpResponseStatus.OK);
        if (uri.contains("empty-length") || uri.contains("early")) {
          response.headers().set(HttpHeaderNames.CONTENT_LENGTH, 0);
        }
        if (uri.contains("chunked")) {
          HttpUtil.setTransferEncodingChunked(response, true);
        }
        if (uri.contains("text")) {
          response.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/plain");
        }
        if (uri.contains("multipart")) {
          response.headers().set(HttpHeaderNames.CONTENT_TYPE, "multipart/byteranges; boundary=b");
        }
        ingressChannel.writeAndFlush(response);
      }
    };
  }

  class MockUpstream implements Upstream {

    @Override
    public Future<Channel> connect(ChannelHandlerContext downstreamContext) {
      upstreamConnects++;
      Promise<Channel> promise = downstreamContext.executor().newPromise();
      if (deferConnect) {
        return pendingConnect = promise;
      }
      Channel upstreamChannel = upstreamChannel(downstreamContext.channel());
      promise.setSuccess(upstreamChannel);
      return promise;
    }
  }
}
