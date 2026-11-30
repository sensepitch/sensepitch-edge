package org.sensepitch.edge;

import static io.netty.util.concurrent.Ticker.newMockTicker;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.sensepitch.edge.IngressTimeoutHandler.RECEIVE_AFTER_SEND;
import static org.sensepitch.edge.IngressTimeoutHandler.RECEIVE_BODY_IDLE;
import static org.sensepitch.edge.IngressTimeoutHandler.RECEIVE_BODY_TOTAL;
import static org.sensepitch.edge.IngressTimeoutHandler.RECEIVE_HANDSHAKE;
import static org.sensepitch.edge.IngressTimeoutHandler.RECEIVE_HEAD;
import static org.sensepitch.edge.IngressTimeoutHandler.SEND_BODY_IDLE;

import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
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
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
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

  EmbeddedChannel ingressChannel = ingressChannel(cfg);

  /// The ingress pipeline under test with the connection configuration
  private EmbeddedChannel ingressChannel(ConnectionConfig config) {
    return ingressChannel(config, TestTls.HANDLER);
  }

  /// The ingress pipeline under test with the connection configuration and the TLS stand-in
  private EmbeddedChannel ingressChannel(ConnectionConfig config, TlsSessionHandler tls) {
    return EmbeddedChannel.builder()
        .ticker(ticker)
        .handlers(
            tls,
            new RequestLoggingHandler(proxyMetrics, requestLog),
            new IngressTimeoutHandler(config, proxyMetrics),
            new DownstreamHandler(new MockUpstream(), proxyMetrics),
            new ExceptionHandler(proxyMetrics))
        .build();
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

  /// The upstream starts responding before the request body is complete, e.g. with an early 413.
  /// The connection does not stay open for another request, it is closed after the rest of the
  /// body was read, see [IngressTimeoutHandler] for why not at once.
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  public void earlyResponseClosesConnectionAfterTheBody(boolean chunked) {
    ingressChannel.writeInbound(requestWithBody("/early-response", chunked));
    rattle();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status().code()).isEqualTo(200);
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("close");
    assertThat(response.headers().contains(LegacyHeaderNames.KEEP_ALIVE)).isFalse();
    ticker.advance(9, SECONDS);
    rattle();
    ingressChannel.writeInbound(new DefaultHttpContent(Unpooled.wrappedBuffer(BODY)));
    ticker.advance(9, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).as("receiving moves the receive timeout").isTrue();
    ingressChannel.writeInbound(new DefaultLastHttpContent(Unpooled.wrappedBuffer(BODY)));
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat((Object) ingressChannel.readOutbound()).isNull();
    assertThat(timeouts(SanitizeHostHandler.NIL_HOST, RECEIVE_AFTER_SEND)).isEqualTo(0);
    assertThat(requestLogCapture.lines())
        .singleElement()
        .asString()
        .contains("POST /early-response HTTP/1.1 200");
  }

  /// After an early response the client stops sending the body: the connection is closed after the
  /// receive timeout, without a 408, the request was answered already.
  @Test
  public void earlyResponseThenClientStalls() {
    ingressChannel.writeInbound(requestWithBody("/early-response", false));
    rattle();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION)).isEqualTo("close");
    ticker.advance(9, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isTrue();
    ticker.advance(1, SECONDS);
    rattle();
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat((Object) ingressChannel.readOutbound()).isNull();
    // the request was logged, so like a keep-alive timeout it counts for the TLS server name
    assertThat(timeouts(SanitizeHostHandler.NIL_HOST, RECEIVE_AFTER_SEND)).isEqualTo(1);
    assertThat(timeouts(SanitizeHostHandler.NIL_HOST, RECEIVE_HEAD)).isEqualTo(0);
    assertThat(requestLogCapture.outcomes())
        .hasSize(1)
        .doesNotContain(RequestOutcome.REQUEST_TIMEOUT);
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
  /// request is answered, the rest of the body is read under the receive timeout, see
  /// [#earlyResponseClosesConnectionAfterTheBody]
  @Test
  public void earlyResponseEndsRequestTimeout() {
    ingressChannel.writeInbound(requestWithBody("/early-response", false, 4));
    rattle();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status()).isEqualTo(HttpResponseStatus.OK);
    // until 27 s, past the deadline of 25 s
    trickle(3);
    assertThat(scheduledTasks()).isEqualTo(1);
    assertThat(ingressChannel.isActive()).isTrue();
    assertThat((Object) ingressChannel.readOutbound()).isNull();
    ingressChannel.writeInbound(new DefaultLastHttpContent(Unpooled.wrappedBuffer(BODY)));
    assertThat(ingressChannel.isActive()).isFalse();
    assertThat((Object) ingressChannel.readOutbound()).isNull();
    assertThat(timeouts(SanitizeHostHandler.MISSING_HOST, RECEIVE_BODY_TOTAL)).isEqualTo(0);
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
    holdConnect = true;
    ingressChannel.writeInbound(requestWithBody("/x", chunked));
    rattle();
    assertThat(ingressChannel.config().isAutoRead()).isFalse();
    ticker.advance(5, SECONDS);
    rattle();
    heldConnect.setFailure(new ConnectException("Connection refused"));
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
    holdConnect = true;
    ingressChannel.writeInbound(requestWithBody("/x", false));
    rattle();
    heldConnect.setFailure(new ConnectException("Connection refused"));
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

  /// The total body timeout is off by default, and a negative value is rejected
  @Test
  public void requestTimeoutDefaultOffAndNegativeRejected() {
    assertThat(ConnectionConfig.DEFAULT.receiveBodyTimeoutSeconds()).isZero();
    assertThatIllegalArgumentException()
        .isThrownBy(() -> cfg.toBuilder().receiveBodyTimeoutSeconds(-1).build())
        .withMessageContaining("receiveBodyTimeoutSeconds");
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
    return upstreamChannel =
        EmbeddedChannel.builder()
            .ticker(ticker)
            .handlers(
                new ChannelOutboundHandlerAdapter() {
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
                            uri.contains("no-content")
                                ? HttpResponseStatus.NO_CONTENT
                                : HttpResponseStatus.OK);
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
                      response
                          .headers()
                          .set(HttpHeaderNames.CONTENT_TYPE, "multipart/byteranges; boundary=b");
                    }
                    ingressChannel.writeAndFlush(response);
                  }
                })
            .build();
  }

  /// The next connect of [MockUpstream] stays pending in [#heldConnect], the test completes it
  boolean holdConnect;

  /// The pending connect, see [#holdConnect]
  Promise<Channel> heldConnect;

  class MockUpstream implements Upstream {

    @Override
    public Future<Channel> connect(ChannelHandlerContext downstreamContext) {
      Promise<Channel> promise = downstreamContext.executor().newPromise();
      if (holdConnect) {
        return heldConnect = promise;
      }
      Channel upstreamChannel = upstreamChannel(downstreamContext.channel());
      promise.setSuccess(upstreamChannel);
      return promise;
    }
  }
}
