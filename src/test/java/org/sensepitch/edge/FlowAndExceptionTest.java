package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.Promise;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/// Request and response flow through [DownstreamHandler] and the upstream, and its error cases,
/// on embedded channels. Some scenarios overlap with step chains that are the place for new
/// scenarios of their topic: upstream failures in [UpstreamFailureBDDTest], informational and
/// final responses in [InformationalResponseBDDTest]. The tests here keep the checks the step
/// chains do not make, e.g. the release of a pending request body or the outcome counter.
///
/// @author Jens Wilke
public class FlowAndExceptionTest {

  @RegisterExtension LogCapture logs = new LogCapture();

  ProxyMetrics proxyMetrics = new ProxyMetrics();

  /// When set, [MockUpstream] fails to connect with this cause
  Throwable connectFailure;

  /// When set, every write to the upstream channel fails
  boolean failUpstreamWrites;

  /// When set, [MockUpstream] returns a pending connect, completed by the test via
  /// [#pendingConnect]
  boolean deferConnect;

  Promise<Channel> pendingConnect;

  RequestLogCapture requestLogCapture = new RequestLogCapture();
  RequestLogger requestLog = requestLogCapture.plainText();

  EmbeddedChannel upstreamChannel;

  /// Simulates a slow client, see [FlushBlocker], set for each ingress channel
  FlushBlocker ingressFlushBlocker;

  /// Keeps the writes to the client pending, see [HeldWrites], set for each ingress channel
  HeldWrites heldWrites;

  /// Simulates a slow upstream, see [FlushBlocker]
  FlushBlocker upstreamFlushBlocker = new FlushBlocker();

  EmbeddedChannel ingressChannel = ingressChannel(null);

  /// @param remote remote address of the client, or `null` for the default of [EmbeddedChannel]
  EmbeddedChannel ingressChannel(SocketAddress remote) {
    // a handler instance can only be in one pipeline, so every ingress channel gets its own
    ingressFlushBlocker = new FlushBlocker();
    heldWrites = new HeldWrites();
    ChannelHandler[] handlers = {
      heldWrites,
      ingressFlushBlocker,
      TestTls.HANDLER,
      // in front like in Proxy#addHttpHandlers, for the HSTS policy of the responses
      new StrictTransportSecurityHandler(),
      new RequestLoggingHandler(proxyMetrics, requestLog),
      new IngressTimeoutHandler(ConnectionConfig.DEFAULT, proxyMetrics),
      new DownstreamHandler(new MockUpstream(), proxyMetrics),
      new ExceptionHandler(proxyMetrics)
    };
    if (remote == null) {
      return new EmbeddedChannel(handlers);
    }
    return new EmbeddedChannel(handlers) {
      @Override
      protected SocketAddress remoteAddress0() {
        return remote;
      }
    };
  }

  // ch.config().setWriteBufferWaterMark(new WriteBufferWaterMark(1, 2));
  @Test
  public void messageIsBufferedInUpstreamAndWrittenAfterFlush() {
    assertThat(upstreamChannel).isNull();
    assertThat(ingressChannel.isActive()).isTrue();
    ingressChannel.writeInbound(
        new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/post"));
    assertThat(upstreamChannel).isNotNull();
    var obj = upstreamChannel.readOutbound();
    assertThat(obj).isNull();
    upstreamChannel.flush();
    obj = upstreamChannel.readOutbound();
    assertThat(obj).isNotNull();
  }

  @Test
  public void upstreamChannelIsFlushed() {
    assertThat(upstreamChannel).isNull();
    assertThat(ingressChannel.isActive()).isTrue();
    ingressChannel.writeInbound(
        new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/post"));
    upstreamChannel.config().setWriteBufferWaterMark(new WriteBufferWaterMark(1000, 2000));
    ingressChannel.writeInbound(new DefaultHttpContent(Unpooled.copiedBuffer(new byte[1000])));
    assertThat(upstreamChannel.isWritable())
        .isTrue()
        .describedAs("Channel writable, buffer not full");
    assertThat(ingressChannel.config().getOption(ChannelOption.AUTO_READ))
        .isTrue()
        .describedAs("Ingress is reading");
    assertThat((Object) upstreamChannel.readOutbound()).isNull();
    ;
    ingressChannel.writeInbound(new DefaultHttpContent(Unpooled.copiedBuffer(new byte[1000])));
    assertThat((Object) upstreamChannel.readOutbound()).isNotNull();
    assertThat(upstreamChannel.isWritable())
        .isTrue()
        .describedAs("Channel writable, buffer not full");
    assertThat(ingressChannel.config().getOption(ChannelOption.AUTO_READ))
        .isTrue()
        .describedAs("Ingress is reading");
  }

  @Test
  public void upstreamConnectionReset() {
    ingressChannel.writeInbound(
        new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/post"));
    ingressChannel.writeInbound(new DefaultLastHttpContent());
    upstreamChannel.pipeline().fireExceptionCaught(new SocketException("Connection reset"));
  }

  /// A request with body: reading from the client pauses until the upstream is connected, so a
  /// large upload is not buffered in memory. Content that was already received is forwarded in
  /// order after the connect.
  @Test
  public void requestBodyWaitsForUpstreamConnect() {
    deferConnect = true;
    HttpRequest post = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/form");
    HttpUtil.setContentLength(post, 3);
    ingressChannel.writeInbound(post);
    assertThat(ingressChannel.config().isAutoRead()).isFalse();
    ingressChannel.writeInbound(new DefaultHttpContent(Unpooled.copiedBuffer(new byte[] {1, 2})));
    ingressChannel.writeInbound(new DefaultLastHttpContent(Unpooled.copiedBuffer(new byte[] {3})));
    pendingConnect.setSuccess(upstreamChannel(ingressChannel));
    rattle();
    assertThat(ingressChannel.config().isAutoRead()).isTrue();
    assertThat((Object) upstreamChannel.readOutbound()).isSameAs(post);
    HttpContent first = upstreamChannel.readOutbound();
    assertThat(first.content().readableBytes()).isEqualTo(2);
    first.release();
    LastHttpContent last = upstreamChannel.readOutbound();
    assertThat(last.content().readableBytes()).isEqualTo(1);
    last.release();
    assertThat(post.headers().get("X-Forwarded-Proto")).isEqualTo("https");
  }

  /// Without a body reading is not paused.
  @Test
  public void requestWithoutBodyKeepsReading() {
    deferConnect = true;
    ingressChannel.writeInbound(new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/"));
    assertThat(ingressChannel.config().isAutoRead()).isTrue();
    pendingConnect.setSuccess(upstreamChannel(ingressChannel));
    rattle();
    ingressChannel.finishAndReleaseAll();
  }

  /// Slow client: while the response cannot be written out, the proxy stops reading from the
  /// upstream, so a large response is not buffered in memory. Reading resumes once the client
  /// catches up.
  @Test
  public void slowClientThrottlesUpstream() {
    sendGetRequest();
    rattle();
    ingressChannel.config().setWriteBufferWaterMark(new WriteBufferWaterMark(1000, 2000));
    ingressFlushBlocker.blocked = true;
    HttpResponse response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
    HttpUtil.setTransferEncodingChunked(response, true);
    upstreamChannel.writeInbound(
        response, new DefaultHttpContent(Unpooled.copiedBuffer(new byte[5000])));
    rattle();
    assertThat(ingressChannel.isWritable()).isFalse();
    assertThat(upstreamChannel.config().isAutoRead()).isFalse();
    ingressFlushBlocker.release(ingressChannel);
    rattle();
    assertThat(ingressChannel.isWritable()).isTrue();
    assertThat(upstreamChannel.config().isAutoRead()).isTrue();
    assertThat((Object) readSkippingEmptyBuffers(ingressChannel)).isSameAs(response);
    HttpContent content = readSkippingEmptyBuffers(ingressChannel);
    assertThat(content.content().readableBytes()).isEqualTo(5000);
    content.release();
    ingressChannel.finishAndReleaseAll();
  }

  /// Slow upstream: while a request body cannot be written to the upstream, the proxy stops
  /// reading from the client. Reading resumes once the upstream catches up.
  @Test
  public void slowUpstreamThrottlesClient() {
    HttpRequest post = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/upload");
    HttpUtil.setTransferEncodingChunked(post, true);
    ingressChannel.writeInbound(post);
    rattle();
    upstreamChannel.config().setWriteBufferWaterMark(new WriteBufferWaterMark(1000, 2000));
    upstreamFlushBlocker.blocked = true;
    ingressChannel.writeInbound(new DefaultHttpContent(Unpooled.copiedBuffer(new byte[5000])));
    rattle();
    assertThat(upstreamChannel.isWritable()).isFalse();
    assertThat(ingressChannel.config().isAutoRead()).isFalse();
    upstreamFlushBlocker.release(upstreamChannel);
    rattle();
    assertThat(upstreamChannel.isWritable()).isTrue();
    assertThat(ingressChannel.config().isAutoRead()).isTrue();
    upstreamChannel.finishAndReleaseAll();
    ingressChannel.finishAndReleaseAll();
  }

  /// Slow upstream that is still unwritable after a flush, the buffer filled again meanwhile: the
  /// proxy flushes again until it is writable, then the client reads resume.
  @Test
  public void upstreamStillUnwritableAfterFlushIsFlushedAgain() {
    startUploadToBlockedUpstream();
    upstreamFlushBlocker.holdUnwritable(upstreamChannel, 2);
    upstreamFlushBlocker.release(upstreamChannel);
    rattle();
    assertThat(upstreamFlushBlocker.flushes).isGreaterThanOrEqualTo(2);
    assertThat(upstreamChannel.isWritable()).isTrue();
    assertThat(ingressChannel.config().isAutoRead()).isTrue();
    upstreamChannel.finishAndReleaseAll();
    ingressChannel.finishAndReleaseAll();
  }

  /// A failed flush toward the upstream, here because it closed, is not repeated
  @Test
  public void upstreamClosedDuringFlushIsNotFlushedAgain() {
    startUploadToBlockedUpstream();
    upstreamChannel.close();
    rattle();
    assertThat(upstreamFlushBlocker.flushes).isZero();
    ingressChannel.finishAndReleaseAll();
  }

  /// Request headers and a body chunk that does not fit, the upstream is unwritable and its flush
  /// is held by [#upstreamFlushBlocker]
  private void startUploadToBlockedUpstream() {
    HttpRequest post = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/upload");
    HttpUtil.setTransferEncodingChunked(post, true);
    ingressChannel.writeInbound(post);
    rattle();
    upstreamChannel.config().setWriteBufferWaterMark(new WriteBufferWaterMark(1000, 2000));
    upstreamFlushBlocker.blocked = true;
    ingressChannel.writeInbound(new DefaultHttpContent(Unpooled.copiedBuffer(new byte[5000])));
    rattle();
    assertThat(upstreamChannel.isWritable()).isFalse();
    assertThat(ingressChannel.config().isAutoRead()).isFalse();
  }

  /// Slow client that is still unwritable after a flush: the proxy flushes again until it is
  /// writable, then the upstream reads resume.
  @Test
  public void clientStillUnwritableAfterFlushIsFlushedAgain() {
    startResponseToBlockedClient();
    ingressFlushBlocker.holdUnwritable(ingressChannel, 2);
    ingressFlushBlocker.release(ingressChannel);
    rattle();
    assertThat(ingressFlushBlocker.flushes).isGreaterThanOrEqualTo(2);
    assertThat(ingressChannel.isWritable()).isTrue();
    assertThat(upstreamChannel.config().isAutoRead()).isTrue();
    ingressChannel.finishAndReleaseAll();
  }

  /// A failed flush toward the client, here because it closed, is not repeated
  @Test
  public void clientClosedDuringFlushIsNotFlushedAgain() {
    startResponseToBlockedClient();
    ingressChannel.close();
    rattle();
    assertThat(ingressFlushBlocker.flushes).isZero();
    ingressChannel.finishAndReleaseAll();
  }

  /// A response chunk that does not fit, the client is unwritable and its flush is held by
  /// [#ingressFlushBlocker]
  private void startResponseToBlockedClient() {
    sendGetRequest();
    rattle();
    ingressChannel.config().setWriteBufferWaterMark(new WriteBufferWaterMark(1000, 2000));
    ingressFlushBlocker.blocked = true;
    HttpResponse response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
    HttpUtil.setTransferEncodingChunked(response, true);
    upstreamChannel.writeInbound(
        response, new DefaultHttpContent(Unpooled.copiedBuffer(new byte[5000])));
    rattle();
    assertThat(ingressChannel.isWritable()).isFalse();
    assertThat(upstreamChannel.config().isAutoRead()).isFalse();
  }

  /// The response travels from upstream via [ForwardHandler] to the client, hop-by-hop headers are
  /// not forwarded. There is no connection pool, so the upstream connection is closed after the
  /// response, also if the upstream offers keep alive. The client connection stays open.
  @Test
  public void responseIsForwardedAndUpstreamClosed() {
    sendGetRequest();
    HttpResponse response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
    response.headers().set(LegacyHeaderNames.KEEP_ALIVE, "timeout=5");
    response.headers().set(HttpHeaderNames.CONTENT_LENGTH, 3);
    HttpContent content = new DefaultHttpContent(Unpooled.copiedBuffer(new byte[] {1, 2, 3}));
    upstreamChannel.writeInbound(response, content, new DefaultLastHttpContent());
    rattle();
    assertThat((Object) ingressChannel.readOutbound()).isSameAs(response);
    // the upstream's value is dropped, IngressTimeoutHandler sets the one of the proxy
    assertThat(response.headers().get(LegacyHeaderNames.KEEP_ALIVE)).isNotEqualTo("timeout=5");
    HttpContent received = ingressChannel.readOutbound();
    assertThat(received.content().readableBytes()).isEqualTo(3);
    received.release();
    assertThat((Object) ingressChannel.readOutbound()).isInstanceOf(LastHttpContent.class);
    assertThat(upstreamChannel.isOpen()).isFalse();
    assertThat(ingressChannel.isOpen()).isTrue();
  }

  @ParameterizedTest
  @CsvSource({
    ", false, max-age=31536000",
    "max-age=0, false, max-age=0",
    "max-age=60, true, max-age=31536000"
  })
  void forwardedResponseCarriesOneHstsPolicy(String policy, boolean hopByHop, String expected) {
    sendGetRequest();
    HttpResponse response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
    if (policy != null) {
      response.headers().set("sTrIcT-TrAnSpOrT-SeCuRiTy", policy);
    }
    if (hopByHop) {
      response.headers().set(HttpHeaderNames.CONNECTION, "Strict-Transport-Security");
    }
    try {
      upstreamChannel.writeInbound(response, LastHttpContent.EMPTY_LAST_CONTENT);
      rattle();
      HttpResponse received = ingressChannel.readOutbound();
      assertThat(received.headers().getAll("Strict-Transport-Security")).containsExactly(expected);
    } finally {
      ingressChannel.finishAndReleaseAll();
      upstreamChannel.finishAndReleaseAll();
    }
  }

  /// Upstream sends `Connection: close`, the upstream connection is closed like after every
  /// response.
  @Test
  public void upstreamConnectionCloseIsClosed() {
    sendGetRequest();
    HttpResponse response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
    response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
    upstreamChannel.writeInbound(response, new DefaultLastHttpContent());
    rattle();
    assertThat(upstreamChannel.isOpen()).isFalse();
    ingressChannel.finishAndReleaseAll();
  }

  /// Data arriving after the response is complete has nowhere to go and must be released. The
  /// upstream connection is closed after the response, so this only happens when the extra bytes
  /// are decoded within the same read as the end of the response.
  @Test
  public void unexpectedDataFromUpstreamIsDropped() {
    sendGetRequest();
    HttpContent stray = new DefaultHttpContent(Unpooled.copiedBuffer(new byte[] {1}));
    upstreamChannel.writeInbound(
        new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK),
        new DefaultLastHttpContent(),
        stray);
    rattle();
    ingressChannel.finishAndReleaseAll();
    assertThat(upstreamChannel.isOpen()).isFalse();
    assertThat(stray.refCnt()).isZero();
    assertThat(logs.entries())
        .filteredOn(e -> e.source().equals(ForwardHandler.class.getName()))
        .singleElement()
        .satisfies(
            e -> {
              assertThat(e.info().level()).isEqualTo(Level.DEBUG);
              assertThat(e.info().channel()).isSameAs(upstreamChannel);
              assertThat(e.message()).contains("downstream is null", "DefaultHttpContent");
            });
    assertThat(upstreamErrors("unexpected_data")).isOne();
    assertThat(requestLogCapture.outcomes()).containsExactly(RequestOutcome.COMPLETED);
    assertThat(logs.errors()).isEmpty();
  }

  /// Finishing the response releases only a read pause imposed by this exchange.
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  public void earlyResponseRestoresClientReadState(boolean initiallyReading) {
    EmbeddedChannel downstream = new EmbeddedChannel();
    EmbeddedChannel upstream = (EmbeddedChannel) upstreamChannel(downstream);
    try {
      downstream.config().setAutoRead(initiallyReading);
      upstream.config().setWriteBufferWaterMark(new WriteBufferWaterMark(1000, 2000));
      upstreamFlushBlocker.blocked = true;
      upstream.writeAndFlush(Unpooled.wrappedBuffer(new byte[5000]));
      upstream.runPendingTasks();
      assertThat(upstream.isWritable()).isFalse();
      assertThat(downstream.config().isAutoRead()).isFalse();

      upstream.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);

      assertThat((Object) downstream.readOutbound()).isSameAs(LastHttpContent.EMPTY_LAST_CONTENT);
      assertThat(upstream.isWritable()).isFalse();
      assertThat(downstream.config().isAutoRead()).isEqualTo(initiallyReading);
    } finally {
      upstreamFlushBlocker.release(upstream);
      upstream.finishAndReleaseAll();
      downstream.finishAndReleaseAll();
    }
  }

  /// An upstream that becomes writable again releases only a read pause imposed by this exchange,
  /// the other way out of the pause besides [#earlyResponseRestoresClientReadState(boolean)].
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  public void writableAgainRestoresClientReadState(boolean initiallyReading) {
    EmbeddedChannel downstream = new EmbeddedChannel();
    EmbeddedChannel upstream = (EmbeddedChannel) upstreamChannel(downstream);
    try {
      downstream.config().setAutoRead(initiallyReading);
      upstream.config().setWriteBufferWaterMark(new WriteBufferWaterMark(1000, 2000));
      upstreamFlushBlocker.blocked = true;
      upstream.writeAndFlush(Unpooled.wrappedBuffer(new byte[5000]));
      upstream.runPendingTasks();
      assertThat(upstream.isWritable()).isFalse();
      assertThat(downstream.config().isAutoRead()).isFalse();

      upstreamFlushBlocker.release(upstream);
      upstream.runPendingTasks();

      assertThat(upstream.isWritable()).isTrue();
      assertThat(downstream.config().isAutoRead()).isEqualTo(initiallyReading);
    } finally {
      upstream.finishAndReleaseAll();
      downstream.finishAndReleaseAll();
    }
  }

  @Test
  public void writabilityChangeAfterResponseIsIgnored() {
    EmbeddedChannel downstream = new EmbeddedChannel();
    EmbeddedChannel upstream =
        new EmbeddedChannel(new ForwardHandler(downstream, proxyMetrics, "upstream"));
    try {
      logs.warnProblems();
      upstream.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);
      assertThat((Object) downstream.readOutbound()).isSameAs(LastHttpContent.EMPTY_LAST_CONTENT);

      upstream.pipeline().fireChannelWritabilityChanged();

      assertThat(upstream.isOpen()).isTrue();
      assertThat(upstreamErrors("exception_without_request")).isZero();
      assertThat(logs.messages(ForwardHandler.class)).isEmpty();
    } finally {
      upstream.finishAndReleaseAll();
      downstream.finishAndReleaseAll();
    }
  }

  /// An exception after the response reaches no ingress handler, so it is counted here
  @Test
  public void upstreamExceptionAfterTheResponseIsCounted() {
    EmbeddedChannel upstream =
        new EmbeddedChannel(new ForwardHandler(null, proxyMetrics, "upstream"));
    upstream.pipeline().fireExceptionCaught(new IOException("late failure"));
    assertThat(upstreamErrors("exception_without_request")).isOne();
    assertThat(upstream.isOpen()).isFalse();
    assertThat(logs.errors()).isEmpty();
  }

  double upstreamErrors(String type) {
    return proxyMetrics.upstreamErrorCounter.labelValues("upstream", type).get();
  }

  @Test
  public void proxyHeadersAreAdded() {
    ingressChannel = ingressChannel(new InetSocketAddress("192.0.2.7", 4711));
    HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/");
    request.headers().set("X-Forwarded-For", "203.0.113.1");
    ingressChannel.writeInbound(request);
    upstreamChannel.flush();
    HttpRequest forwarded = upstreamChannel.readOutbound();
    assertThat(forwarded.headers().getAll("X-Forwarded-For")).containsExactly("192.0.2.7");
    assertThat(forwarded.headers().get("X-Forwarded-Proto")).isEqualTo("https");
  }

  /// No pipelining, a second request before the response is complete is refused.
  @Test
  public void secondRequestIsRejected() {
    sendGetRequest();
    ingressChannel.writeInbound(new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/2"));
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status().code()).isEqualTo(400);
    assertThat(ingressChannel.isOpen()).isFalse();
    assertThat(requestLogCapture.lines()).isNotEmpty();
    assertThat(logs.entries())
        .filteredOn(e -> e.source().equals(DownstreamHandler.class.getName()))
        .singleElement()
        .satisfies(
            e -> {
              assertThat(e.info().level()).isEqualTo(Level.DEBUG);
              assertThat(e.info().channel()).isSameAs(ingressChannel);
              assertThat(e.message()).contains("another request is unexpected", "phase=waiting");
            });
    assertThat(
            proxyMetrics
                .ingressErrorCounter
                .labelValues(SanitizeHostHandler.MISSING_HOST, "waiting", "another_request")
                .get())
        .isOne();
    assertThat(logs.errors()).isEmpty();
  }

  /// A request head pipelined while the edge waits for the upstream is refused with a 400 by the
  /// [DownstreamHandler]. The request log has one line, for the first request with the 400 the
  /// client got; the refused head is not counted as a started request and its body does not count.
  @Test
  public void pipelinedRequestWhileWaitingIsLoggedAsTheFirstRequest() {
    heldWrites.holding = true;
    ingressChannel.writeInbound(
        request(HttpMethod.POST, "/1"), new DefaultLastHttpContent(body(2)));
    rattle();
    ingressChannel.writeInbound(request(HttpMethod.POST, "/2"), new DefaultHttpContent(body(3)));
    RequestLoggingHandler handler = ingressChannel.pipeline().get(RequestLoggingHandler.class);
    assertThat(handler.request().uri()).isEqualTo("/1");
    assertThat(handler.requestBodyBytes()).isEqualTo(2);
    assertThat(requestLogCapture.lines()).isEmpty();
    heldWrites.succeed();
    rattle();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status().code()).isEqualTo(400);
    assertThat(ingressChannel.isOpen()).isFalse();
    assertThat(requestLogCapture.lines())
        .singleElement()
        .asString()
        .contains("POST /1 HTTP/1.1", " 400 ");
    assertRequestCounts(1, 1, 0);
  }

  /// A request head pipelined while the response is sent closes the connection, the
  /// [DownstreamHandler] cannot answer it. The first request is logged once, as aborted.
  @Test
  public void pipelinedRequestWhileRespondingIsLoggedAsTheFirstRequest() {
    ingressChannel.writeInbound(request(HttpMethod.GET, "/1"), new DefaultLastHttpContent());
    rattle();
    HttpResponse response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
    HttpUtil.setTransferEncodingChunked(response, true);
    upstreamChannel.writeInbound(response);
    rattle();
    ingressChannel.writeInbound(request(HttpMethod.GET, "/2"), new DefaultLastHttpContent());
    rattle();
    assertThat(ingressChannel.isOpen()).isFalse();
    assertThat(requestLogCapture.lines())
        .singleElement()
        .asString()
        .contains("GET /1 HTTP/1.1", " 499 ");
    assertThat(requestLogCapture.outcomes()).containsExactly(RequestOutcome.CLIENT_ABORTED);
    assertRequestCounts(1, 0, 1);
  }

  /// A request read while the last write of the previous response is still pending, e.g. to a
  /// slow reader, logs the previous request as completed and starts its own. The pending write
  /// completing afterwards belongs to no exchange any more.
  @Test
  public void requestWhileTheLastWriteIsPendingIsLoggedSeparately() {
    heldWrites.holding = true;
    respondToRequest("/1", HttpResponseStatus.OK);
    assertThat(requestLogCapture.lines()).isEmpty();
    heldWrites.holding = false;
    ingressChannel.writeInbound(request(HttpMethod.GET, "/2"), new DefaultLastHttpContent());
    assertThat(requestLogCapture.lines())
        .singleElement()
        .asString()
        .contains("GET /1 HTTP/1.1", " 200 ");
    heldWrites.succeed();
    rattle();
    respond(HttpResponseStatus.NOT_FOUND);
    assertThat(requestLogCapture.lines()).hasSize(2);
    assertThat(requestLogCapture.lines().get(1)).contains("GET /2 HTTP/1.1", " 404 ");
    assertThat(requestLogCapture.outcomes())
        .containsExactly(RequestOutcome.COMPLETED, RequestOutcome.COMPLETED);
    assertThat(ingressChannel.isOpen()).isTrue();
    assertRequestCounts(2, 2, 0);
  }

  /// Limitation: once the next request started, a failure of the pending last write of the
  /// previous response is not reported, that request was logged as completed already.
  @Test
  public void failureOfAPendingLastWriteAfterTheNextRequestIsNotReported() {
    heldWrites.holding = true;
    respondToRequest("/1", HttpResponseStatus.OK);
    heldWrites.holding = false;
    ingressChannel.writeInbound(request(HttpMethod.GET, "/2"), new DefaultLastHttpContent());
    rattle();
    respond(HttpResponseStatus.NOT_FOUND);
    heldWrites.fail(new IOException("Broken pipe"));
    rattle();
    assertThat(requestLogCapture.lines()).hasSize(2);
    assertThat(requestLogCapture.lines().get(0)).contains("GET /1 HTTP/1.1", " 200 ");
    assertThat(requestLogCapture.lines().get(1)).contains("GET /2 HTTP/1.1", " 404 ");
    assertThat(requestLogCapture.outcomes())
        .containsExactly(RequestOutcome.COMPLETED, RequestOutcome.COMPLETED);
    assertRequestCounts(2, 2, 0);
  }

  /// Keep-alive requests one after the other each get their line
  @Test
  public void keepAliveRequestsAreLoggedEach() {
    respondToRequest("/1", HttpResponseStatus.OK);
    respondToRequest("/2", HttpResponseStatus.NOT_FOUND);
    assertThat(requestLogCapture.lines()).hasSize(2);
    assertThat(requestLogCapture.lines().get(0)).contains("GET /1 HTTP/1.1", " 200 ");
    assertThat(requestLogCapture.lines().get(1)).contains("GET /2 HTTP/1.1", " 404 ");
    assertRequestCounts(2, 2, 0);
  }

  private static HttpRequest request(HttpMethod method, String uri) {
    HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, method, uri);
    if (method == HttpMethod.POST) {
      HttpUtil.setTransferEncodingChunked(request, true);
    }
    return request;
  }

  private static ByteBuf body(int bytes) {
    return Unpooled.copiedBuffer(new byte[bytes]);
  }

  /// Sends a GET request and lets the upstream answer it with an empty response of `status`
  private void respondToRequest(String uri, HttpResponseStatus status) {
    ingressChannel.writeInbound(request(HttpMethod.GET, uri), new DefaultLastHttpContent());
    rattle();
    respond(status);
  }

  /// Lets the upstream of the active exchange answer with an empty response of `status`
  private void respond(HttpResponseStatus status) {
    HttpResponse response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, status);
    HttpUtil.setContentLength(response, 0);
    upstreamChannel.writeInbound(response, LastHttpContent.EMPTY_LAST_CONTENT);
    rattle();
  }

  /// Checks the ingress request counters, that nothing is in flight and the request log had no
  /// error
  private void assertRequestCounts(int started, int completed, int aborted) {
    String ingress = SanitizeHostHandler.MISSING_HOST;
    assertThat(proxyMetrics.ingressRequestsStarted.labelValues(ingress).get()).isEqualTo(started);
    assertThat(proxyMetrics.ingressRequestsCompleted.labelValues(ingress).get())
        .isEqualTo(completed);
    assertThat(proxyMetrics.ingressRequestsAborted.labelValues(ingress).get()).isEqualTo(aborted);
    assertThat(proxyMetrics.ingressRequestsInFlight()).isZero();
    assertThat(proxyMetrics.upstreamRequestsInFlight()).isEmpty();
    assertThat(proxyMetrics.requestLogErrorCounter.get()).isZero();
  }

  /// Body content without a request has no upstream to go to.
  @Test
  public void contentWithoutRequestIsReleased() {
    HttpContent content = new DefaultHttpContent(Unpooled.copiedBuffer(new byte[] {1}));
    LastHttpContent last = new DefaultLastHttpContent(Unpooled.copiedBuffer(new byte[] {1}));
    ingressChannel.writeInbound(content, last);
    assertThat(content.refCnt()).isZero();
    assertThat(last.refCnt()).isZero();
    assertThat(upstreamChannel).isNull();
  }

  @Test
  public void upstreamConnectFailureIs502() {
    connectFailure = new SocketException("Connection refused");
    HttpContent body = new DefaultHttpContent(Unpooled.copiedBuffer(new byte[] {1}));
    ingressChannel.writeInbound(
        new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/"),
        body,
        new DefaultLastHttpContent());
    rattle();
    assertThat(body.refCnt()).isZero();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status().code()).isEqualTo(502);
    // generated by the edge after the upstream was dropped, still with the policy
    assertThat(response.headers().getAll("Strict-Transport-Security"))
        .containsExactly("max-age=31536000");
    assertThat(ingressChannel.isOpen()).isFalse();
    assertThat(requestLogCapture.lines()).anySatisfy(l -> assertThat(l).contains("502"));
    assertThat(requestLogCapture.outcomes())
        .containsExactly(RequestOutcome.UPSTREAM_CONNECT_FAILED);
  }

  @Test
  public void upstreamWriteFailureIs502() {
    failUpstreamWrites = true;
    sendGetRequest();
    rattle();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status().code()).isEqualTo(502);
    assertThat(response.status().reasonPhrase()).isEqualTo("Upstream write problem");
    assertThat(ingressChannel.isOpen()).isFalse();
    assertThat(requestLogCapture.outcomes()).containsExactly(RequestOutcome.UPSTREAM_WRITE_FAILED);
    assertThat(
            proxyMetrics
                .requestOutcomeCounter
                .labelValues(
                    SanitizeHostHandler.MISSING_HOST, RequestOutcome.UPSTREAM_WRITE_FAILED.value())
                .getLongValue())
        .isEqualTo(1);
  }

  /// An exception on the upstream connection while waiting for the response ends the ingress
  /// request with a 502 and closes the upstream.
  @Test
  public void upstreamExceptionWhileWaitingIs502() {
    sendGetRequest();
    upstreamChannel.pipeline().fireExceptionCaught(new SocketException("Connection reset"));
    rattle();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status().code()).isEqualTo(502);
    assertThat(ingressChannel.isOpen()).isFalse();
    assertThat(upstreamChannel.isOpen()).isFalse();
    assertThat(requestLogCapture.lines()).singleElement().asString().contains("Connection reset");
    assertThat(requestLogCapture.outcomes()).containsExactly(RequestOutcome.EDGE_ERROR);
    // the 502 is the edge's, though it passes the DownstreamHandler on its way out
    assertThat(requestLogCapture.sources()).containsExactly(ResponseSource.EDGE);
    assertThat(
            proxyMetrics
                .ingressErrorCounter
                .labelValues(SanitizeHostHandler.MISSING_HOST, "waiting", "other")
                .get())
        .isEqualTo(1);
    assertThat(logs.messages(ForwardHandler.class)).isEmpty();
    assertThat(logs.errors()).isEmpty();
  }

  /// With the production levels, an upstream exception during an exchange gives one `WARNING`: by
  /// the [ExceptionHandler] that counts it, naming its series, with the stack trace the request log
  /// does not have. The [ForwardHandler] that sees it first does not log it. The upstream
  /// close that follows is no `closed_in_flight`, the event is counted once.
  @Test
  public void upstreamExceptionDuringTheExchangeWarnsOnceNamingTheSeries() {
    logs.warnProblems();
    sendGetRequest();
    upstreamChannel.pipeline().fireExceptionCaught(new SocketException("Connection reset"));
    rattle();
    assertThat(logs.entries())
        .filteredOn(e -> e.info().level() == Level.WARNING)
        .singleElement()
        .satisfies(
            e -> {
              assertThat(e.source()).isEqualTo(ExceptionHandler.class.getName());
              assertThat(e.info().message())
                  .endsWith(
                      " (first occurrence counted in sensepitch_ingress_request_errors_total"
                          + "{ingress=\"missing_host\",phase=\"waiting\",type=\"other\"}, further"
                          + " ones are logged at DEBUG)")
                  .doesNotContain(ExceptionHandler.class.getSimpleName());
            });
    assertThat(logs.messages(ForwardHandler.class)).isEmpty();
    assertThat(upstreamErrors("closed_in_flight")).isZero();
  }

  /// A failed connect and a failed write are counted by their outcome and recorded in the request
  /// log with the cause, so even with the production levels there is no diagnostic line, see
  /// [ProxyLogger] "Levels"
  @Test
  public void upstreamConnectAndWriteFailuresAreNotLogged() {
    logs.warnProblems();
    connectFailure = new SocketException("Connection refused");
    sendGetRequest();
    rattle();
    connectFailure = null;
    failUpstreamWrites = true;
    ingressChannel = ingressChannel(null);
    sendGetRequest();
    rattle();
    assertThat(logs.messages(DownstreamHandler.class)).isEmpty();
    assertThat(requestLogCapture.outcomes())
        .containsExactly(
            RequestOutcome.UPSTREAM_CONNECT_FAILED, RequestOutcome.UPSTREAM_WRITE_FAILED);
  }

  @Test
  /// A possible bug of ours is a request level event as well: counted as ingress error `other`,
  /// logged at debug with its stack trace, see [ProxyLogger]
  public void upstreamInternalFailureIsCountedAnd502() {
    sendGetRequest();
    IllegalStateException cause = new IllegalStateException("upstream handler bug");
    upstreamChannel.pipeline().fireExceptionCaught(cause);
    rattle();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status().code()).isEqualTo(502);
    assertThat(ingressChannel.isOpen()).isFalse();
    assertThat(upstreamChannel.isOpen()).isFalse();
    assertThat(requestLogCapture.lines())
        .singleElement()
        .asString()
        .contains("upstream handler bug");
    assertThat(
            proxyMetrics
                .ingressErrorCounter
                .labelValues(SanitizeHostHandler.MISSING_HOST, "waiting", "other")
                .get())
        .isOne();
    assertThat(logs.errors()).isEmpty();
    assertThat(logs.entries())
        .filteredOn(e -> e.source().equals(ExceptionHandler.class.getName()))
        .singleElement()
        .satisfies(
            e -> {
              assertThat(e.info().level()).isEqualTo(Level.DEBUG);
              assertThat(e.error()).hasCause(cause);
            });
  }

  /// The upstream closes before it answered: the client gets a 502 at once instead of waiting for
  /// the response timeout. The close is counted for the upstream; the request log has it as
  /// `upstream_closed`, so there is no diagnostic line.
  @Test
  public void prematureUpstreamClosureIsAnsweredWithBadGateway() {
    sendGetRequest();
    upstreamChannel.unsafe().close(upstreamChannel.voidPromise());
    ingressChannel.runPendingTasks();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status().code()).isEqualTo(502);
    ReferenceCountUtil.release(response);
    assertThat(ingressChannel.isOpen()).isFalse();
    assertThat(upstreamErrors("closed_in_flight")).isOne();
    assertThat(requestLogCapture.outcomes()).containsExactly(RequestOutcome.UPSTREAM_CLOSED);
    assertThat(logs.entries()).isEmpty();
  }

  /// A slow client fills the ingress output buffer. Upstream reading is paused and the buffer is
  /// flushed until it drains.
  @Test
  public void slowClientPausesUpstreamAndFlushes() {
    sendGetRequest();
    ingressChannel.config().setWriteBufferWaterMark(new WriteBufferWaterMark(10, 20));
    upstreamChannel.writeInbound(
        new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK),
        new DefaultHttpContent(Unpooled.copiedBuffer(new byte[100])));
    rattle();
    // the empty buffers are the flushes DownstreamHandler issues while not writable, reading from
    // upstream was paused meanwhile and is resumed after the buffer drained
    assertThat(ingressChannel.outboundMessages())
        .map(o -> o.getClass().getSimpleName())
        .containsExactly(
            "DefaultHttpResponse", "EmptyByteBuf", "DefaultHttpContent", "EmptyByteBuf");
    assertThat(ingressChannel.isWritable()).isTrue();
    assertThat(upstreamChannel.config().isAutoRead()).isTrue();
    ingressChannel.finishAndReleaseAll();
  }

  /// The response of the upstream is forwarded and logged with the upstream as its source
  @Test
  public void upstreamResponseIsLoggedWithItsSource() {
    sendGetRequest();
    upstreamChannel.writeInbound(
        new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK),
        new DefaultLastHttpContent());
    rattle();
    assertThat(requestLogCapture.outcomes()).containsExactly(RequestOutcome.COMPLETED);
    assertThat(requestLogCapture.sources()).containsExactly(ResponseSource.UPSTREAM);
  }

  /// When the client goes away, the upstream connection is closed at once: nobody takes the rest of
  /// the response. The close is the edge's, so it is no upstream error. The request log has the
  /// request as aborted, there is no diagnostic line.
  @Test
  public void ingressInactiveClosesTheUpstream() {
    sendGetRequest();
    closeByPeer();
    assertThat(upstreamChannel.isOpen()).isFalse();
    assertThat(upstreamErrors("closed_in_flight")).isZero();
    // no diagnostic line, the request log has the abort, see ProxyLogger "Levels"
    assertThat(logs.messages(DownstreamHandler.class)).isEmpty();
    assertThat(requestLogCapture.outcomes()).containsExactly(RequestOutcome.CLIENT_ABORTED);
  }

  /// The client closes during the upload, the upstream connects afterwards: that late connection
  /// is closed at once
  @Test
  public void lateUpstreamConnectAfterClientCloseIsClosed() {
    deferConnect = true;
    HttpRequest post = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/form");
    HttpUtil.setContentLength(post, 3);
    ingressChannel.writeInbound(post);
    closeByPeer();
    EmbeddedChannel late = new EmbeddedChannel();
    pendingConnect.setSuccess(late);
    assertThat(late.isOpen()).isFalse();
    assertThat(requestLogCapture.outcomes()).containsExactly(RequestOutcome.CLIENT_ABORTED);
  }

  /// The client closes during the upload while the upstream is still connecting
  @Test
  public void peerCloseDuringUploadIsUnexpected() {
    deferConnect = true;
    HttpRequest post = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/form");
    HttpUtil.setContentLength(post, 3);
    ingressChannel.writeInbound(post);
    closeByPeer();
    // no diagnostic line, the request log has the abort, see ProxyLogger "Levels"
    assertThat(logs.messages(DownstreamHandler.class)).isEmpty();
    pendingConnect.setFailure(new SocketException("Connection refused"));
    assertThat(requestLogCapture.outcomes()).containsExactly(RequestOutcome.CLIENT_ABORTED);
  }

  /// The client closes while the response is sent
  @Test
  public void peerCloseWhileRespondingIsUnexpected() {
    sendGetRequest();
    upstreamChannel.writeInbound(
        new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK));
    rattle();
    closeByPeer();
    // no diagnostic line, the request log has the abort, see ProxyLogger "Levels"
    assertThat(logs.messages(DownstreamHandler.class)).isEmpty();
    ingressChannel.finishAndReleaseAll();
    assertThat(requestLogCapture.outcomes()).containsExactly(RequestOutcome.CLIENT_ABORTED);
  }

  /// The upstream connect failed, but the client closes before the request is complete, so no 502
  /// was sent yet
  @Test
  public void peerCloseAfterConnectFailureIsUnexpected() {
    connectFailure = new SocketException("Connection refused");
    ingressChannel.writeInbound(new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/"));
    closeByPeer();
    // no diagnostic line, the request log has the abort, see ProxyLogger "Levels"
    assertThat(logs.messages(DownstreamHandler.class)).isEmpty();
    assertThat(requestLogCapture.outcomes()).containsExactly(RequestOutcome.CLIENT_ABORTED);
  }

  /// A close after the response, e.g. of an idle keep-alive connection, is expected
  @Test
  public void peerCloseAfterResponseIsExpected() {
    sendGetRequest();
    upstreamChannel.writeInbound(
        new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK),
        new DefaultLastHttpContent());
    rattle();
    closeByPeer();
    assertThat(logs.messages(DownstreamHandler.class)).isEmpty();
    ingressChannel.finishAndReleaseAll();
  }

  /// A close by the proxy during the exchange is expected, whoever requested it logs the reason
  @Test
  public void closeByProxyIsExpected() {
    sendGetRequest();
    ingressChannel.close();
    assertThat(logs.messages(DownstreamHandler.class)).isEmpty();
  }

  /// A connection reset is handled and counted by the [ExceptionHandler], which closes the channel
  @Test
  public void connectionResetIsExpected() {
    sendGetRequest();
    ingressChannel.pipeline().fireExceptionCaught(new SocketException("Connection reset"));
    closeByPeer();
    assertThat(ingressChannel.isOpen()).isFalse();
    assertThat(logs.messages(DownstreamHandler.class)).isEmpty();
  }

  /// An error response closes the connection, e.g. the 502 after a failed upstream connect
  @Test
  public void closeAfterErrorResponseIsExpected() {
    connectFailure = new SocketException("Connection refused");
    sendGetRequest();
    rattle();
    assertThat(ingressChannel.isOpen()).isFalse();
    assertThat(logs.messages(DownstreamHandler.class))
        .noneSatisfy(m -> assertThat(m).startsWith("unexpected close"));
  }

  /// A writability change during the upload after a failed upstream connect has no upstream to
  /// throttle, the exchange goes on until the request is complete and the 502 is sent
  @Test
  public void writabilityChangeAfterConnectFailureIsIgnored() {
    connectFailure = new SocketException("Connection refused");
    ingressChannel.writeInbound(new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/"));
    ingressChannel.pipeline().fireChannelWritabilityChanged();
    assertThat(ingressChannel.isOpen()).isTrue();
    assertThat(logs.errors()).isEmpty();
    ingressChannel.writeInbound(new DefaultLastHttpContent());
    rattle();
    HttpResponse response = ingressChannel.readOutbound();
    assertThat(response.status().code()).isEqualTo(502);
  }

  /// An exception during the upload after a failed upstream connect reaches the [ExceptionHandler],
  /// which closes the connection
  @Test
  public void exceptionAfterConnectFailureIsHandled() {
    connectFailure = new SocketException("Connection refused");
    ingressChannel.writeInbound(new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/"));
    ingressChannel.pipeline().fireExceptionCaught(new SocketException("Connection reset"));
    assertThat(ingressChannel.isOpen()).isFalse();
  }

  /// Closes the ingress channel like the transport does when the peer closes the connection: the
  /// close does not travel through the pipeline, only `channelInactive` is fired.
  private void closeByPeer() {
    ingressChannel.unsafe().close(ingressChannel.voidPromise());
    rattle();
  }

  /// Reads the next outbound message, skipping the empty buffers written to trigger a flush
  @SuppressWarnings("unchecked")
  static <T> T readSkippingEmptyBuffers(EmbeddedChannel channel) {
    Object msg;
    do {
      msg = channel.readOutbound();
    } while (msg instanceof ByteBuf buf && buf.readableBytes() == 0);
    return (T) msg;
  }

  private void sendGetRequest() {
    ingressChannel.writeInbound(
        new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/"),
        new DefaultLastHttpContent());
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
    ChannelHandler forward = new ForwardHandler(ingressChannel, proxyMetrics, "upstream");
    if (failUpstreamWrites) {
      ChannelHandler failWrites =
          new ChannelOutboundHandlerAdapter() {
            @Override
            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
              ReferenceCountUtil.release(msg);
              promise.setFailure(new SocketException("Broken pipe"));
            }
          };
      return upstreamChannel = new EmbeddedChannel(failWrites, forward);
    }
    if (upstreamChannel != null) {
      // a handler instance can only be in one pipeline, a later exchange gets its own
      upstreamFlushBlocker = new FlushBlocker();
    }
    return upstreamChannel = new EmbeddedChannel(upstreamFlushBlocker, forward);
  }

  class MockUpstream implements Upstream {

    /// The `upstream` label of the metrics, the same as the [ForwardHandler] of the test has
    @Override
    public String name() {
      return "upstream";
    }

    /// A network target, so the response counts as one of an upstream, not a static response
    @Override
    public String target() {
      return "upstream.test:80";
    }

    @Override
    public Future<Channel> connect(ChannelHandlerContext downstreamContext) {
      Promise<Channel> promise = downstreamContext.executor().newPromise();
      if (connectFailure != null) {
        promise.setFailure(connectFailure);
        return promise;
      }
      if (deferConnect) {
        return pendingConnect = promise;
      }
      Channel upstreamChannel = upstreamChannel(downstreamContext.channel());
      promise.setSuccess(upstreamChannel);
      return promise;
    }
  }

  /// Holds back flushes while blocked, so written data stays in the outbound buffer and the channel
  /// becomes unwritable, like a peer that does not read fast enough. Placed first in the pipeline,
  /// so it sees the flushes of all other handlers. Water marks used with it need to be well above
  /// the 96 bytes Netty counts per buffer entry, otherwise a single empty flush buffer keeps the
  /// channel unwritable and the flush loops of the handlers never end.
  static class FlushBlocker extends ChannelOutboundHandlerAdapter {

    boolean blocked;

    /// Flushes passed on, see [#holdUnwritable(Channel, int)]
    int flushes;

    /// Flushes left until the channel is writable again, see [#holdUnwritable(Channel, int)]
    private int unwritableFlushes;

    @Override
    public void flush(ChannelHandlerContext ctx) throws Exception {
      if (!blocked) {
        flushes++;
        // writable before passing the last flush on, its listener sees the writable channel
        if (unwritableFlushes > 0 && --unwritableFlushes == 0) {
          ctx.channel().unsafe().outboundBuffer().setUserDefinedWritability(1, true);
        }
        super.flush(ctx);
      }
    }

    /// Keeps the channel unwritable for the next `count` flushes passed on, as if the peer was
    /// slow and the buffer filled again while flushing; then it becomes writable
    void holdUnwritable(Channel channel, int count) {
      unwritableFlushes = count;
      channel.unsafe().outboundBuffer().setUserDefinedWritability(1, false);
    }

    /// Unblocks and flushes what was held back
    void release(EmbeddedChannel channel) {
      blocked = false;
      channel.flush();
    }
  }

  /// Keeps the promises of the writes while [#holding], so a write stays pending until the test
  /// completes it with [#succeed()] or [#fail(Throwable)]. The message itself is passed on.
  static class HeldWrites extends ChannelOutboundHandlerAdapter {

    boolean holding;

    private final List<ChannelPromise> held = new ArrayList<>();

    private ChannelHandlerContext ctx;

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
      this.ctx = ctx;
      if (holding && !promise.isVoid()) {
        held.add(promise);
        ctx.write(msg);
      } else {
        ctx.write(msg, promise);
      }
    }

    /// Completes the held writes
    void succeed() {
      complete(ChannelPromise::trySuccess);
    }

    /// Fails the held writes with `cause`
    void fail(Throwable cause) {
      complete(promise -> promise.tryFailure(cause));
    }

    /// Completes the held writes inside a flush of the channel, as a transport does. So a close by
    /// one of their listeners fires `channelInactive` after all listeners ran, not at once, as an
    /// [EmbeddedChannel] does for a close outside of its own operations. An empty buffer is
    /// written for that.
    private void complete(Consumer<ChannelPromise> completion) {
      List<ChannelPromise> promises = List.copyOf(held);
      held.clear();
      if (promises.isEmpty()) {
        return;
      }
      ChannelPromise inFlush = ctx.newPromise();
      inFlush.addListener(future -> promises.forEach(completion));
      ctx.writeAndFlush(Unpooled.EMPTY_BUFFER, inFlush);
    }
  }
}
