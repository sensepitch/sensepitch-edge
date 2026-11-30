package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.FullHttpResponse;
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
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/// `listen.connection.maxRequestBodyBytes`, see [RequestBodyLimitHandler]. The wiring and the
/// static site run as bytes through the TLS listener's codec of [Proxy#newHttpServerCodec] and the
/// handlers of [Proxy#addHttpHandlers]; what the upstream gets runs on a pipeline with the
/// [DownstreamHandler] and an upstream that records what is forwarded, as in
/// [FlowAndExceptionTest].
///
/// @author Jens Wilke
class RequestBodyLimitTest {

  static final int LIMIT = 10;

  /// Far above any limit of the test, passed with the default, no limit
  static final int LARGE_BODY_BYTES = 100_000;

  final RequestLogCapture requestLog = new RequestLogCapture();
  Proxy proxy;
  EmbeddedChannel channel;

  /// What the upstream of [#upstreamPipeline] got, in order: `head`, `content:<bytes>`, `last`
  final List<String> forwarded = new ArrayList<>();

  EmbeddedChannel upstreamChannel;

  @AfterEach
  void tearDown() {
    if (channel != null) {
      channel.finishAndReleaseAll();
    }
    if (upstreamChannel != null) {
      upstreamChannel.finishAndReleaseAll();
    }
    if (proxy != null) {
      proxy.shutdown();
    }
  }

  // through the production pipeline, static site example.com of CompleteTest.COMMON_CONFIG

  /// A `Content-Length` one byte over the limit gets 413 before the site serves the request
  @Test
  void contentLengthOverTheLimitIs413() {
    useLimit(LIMIT);
    String response = send(post(LIMIT + 1));
    assertThat(response).startsWith("HTTP/1.1 413 Request Entity Too Large\r\n");
    assertThat(response).doesNotContain("a test response");
    assertThat(response.toLowerCase(Locale.ROOT)).contains("\r\nconnection: close\r\n");
    assertThat(channel.isOpen()).isFalse();
    assertThat(requestLog.lines())
        .singleElement()
        .asString()
        .contains("\"" + OtelLogFields.HTTP_RESPONSE_STATUS_CODE + "\":413")
        .contains(
            "\""
                + SensepitchLogFields.REQUEST_OUTCOME
                + "\":\""
                + RequestOutcome.REQUEST_TOO_LARGE.value()
                + "\"");
    assertThat(outcomeCounts()).isEqualTo(Map.of("request_too_large", 1L));
  }

  /// A body of exactly the limit is served
  @Test
  void contentLengthAtTheLimitPasses() {
    useLimit(LIMIT);
    String response = send(post(LIMIT));
    assertThat(response).startsWith("HTTP/1.1 200 OK\r\n").endsWith("a test response");
    assertThat(outcomeCounts()).isEqualTo(Map.of("completed", 1L));
  }

  /// Without the key there is no limit and no handler in the pipeline
  @Test
  void defaultHasNoLimit() {
    assertThat(ConnectionConfig.DEFAULT.maxRequestBodyBytes()).isZero();
    useLimit(0);
    assertThat(channel.pipeline().get(RequestBodyLimitHandler.class)).isNull();
    String response = send(post(LARGE_BODY_BYTES));
    assertThat(response).startsWith("HTTP/1.1 200 OK\r\n").endsWith("a test response");
    assertThat(outcomeCounts()).isEqualTo(Map.of("completed", 1L));
  }

  /// The static site answers on the head, so the connection ends with that response, before a
  /// chunked body could grow over the limit: no second response. The rest of the body is left to
  /// the linger, see [LingeringClose]; this channel cannot half-close, so it is closed at once.
  @Test
  void chunkedBodyAfterTheResponseEndsWithTheConnection() {
    useLimit(LIMIT);
    String head =
        "POST / HTTP/1.1\r\nHost: example.com\r\nTransfer-Encoding: chunked\r\n\r\n" + chunk(LIMIT);
    String response = send(head);
    assertThat(response).startsWith("HTTP/1.1 200 OK\r\n").endsWith("a test response");
    assertThat(channel.isOpen()).isFalse();
    assertThat(outcomeCounts()).isEqualTo(Map.of("completed", 1L));
  }

  /// While the 413 is still being written, the close waits for it: the rest of the refused body
  /// and a pipelined request read meanwhile reach no site, there is one response and the close
  /// follows the write
  @Test
  void pipelinedRequestWhileThe413IsWrittenIsDropped() {
    useLimit(LIMIT);
    HeldWrites held = holdWrites();
    assertThat(send(post(LIMIT + 1) + "GET / HTTP/1.1\r\nHost: example.com\r\n\r\n")).isEmpty();
    assertThat(held.text()).startsWith("HTTP/1.1 413 Request Entity Too Large\r\n");
    assertThat(held.text()).doesNotContain("HTTP/1.1 200").doesNotContain("a test response");
    assertThat(channel.isOpen()).isTrue();
    held.complete();
    assertThat(channel.isOpen()).isFalse();
    assertThat(outcomeCounts()).isEqualTo(Map.of("request_too_large", 1L));
    assertThat(readOutboundText()).startsWith("HTTP/1.1 413 ").doesNotContain("HTTP/1.1 200");
  }

  // what the upstream gets

  /// A chunked body over the limit while the 413 is still being written: the rest of the body and
  /// a pipelined request with its body never reach the upstream and are released
  @Test
  void pipelinedRequestAfterAChunkedBodyOverTheLimitIsDropped() {
    channel = upstreamPipeline();
    HeldWrites held = holdWrites();
    HttpContent crossing = content(2, false);
    HttpContent rest = content(1, true);
    HttpRequest pipelined = chunkedPost();
    HttpContent pipelinedBody = content(1, true);
    channel.writeInbound(
        chunkedPost(), content(LIMIT - 1, false), crossing, rest, pipelined, pipelinedBody);
    assertThat(forwarded).containsExactly("head", "content:" + (LIMIT - 1));
    assertThat(crossing.refCnt()).isZero();
    assertThat(rest.refCnt()).isZero();
    assertThat(pipelinedBody.refCnt()).isZero();
    assertThat(held.messages).singleElement().isInstanceOf(HttpResponse.class);
    assertThat(channel.isOpen()).isTrue();
    held.complete();
    assertThat(channel.isOpen()).isFalse();
    assertThat(readStatus()).isEqualTo(HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE);
    assertThat((Object) channel.readOutbound()).isNull();
    assertThat(forwarded).containsExactly("head", "content:" + (LIMIT - 1));
    assertThat(requestLog.outcomes()).containsExactly(RequestOutcome.REQUEST_TOO_LARGE);
  }

  /// A slow client: the 413 for a chunked body over the limit is still being written when the
  /// upstream, which got the head and the part within the limit, answers. The upstream is dropped
  /// before the 413 is written, so its response does not follow the 413 on the wire; the
  /// connection is closed once the 413 is written.
  @Test
  void upstreamResponseDuringThe413WriteIsNotForwarded() {
    channel = upstreamPipeline();
    HeldWrites held = holdWrites();
    HttpContent crossing = content(2, false);
    channel.writeInbound(chunkedPost(), content(LIMIT - 1, false), crossing);
    assertThat(crossing.refCnt()).isZero();
    assertThat(held.messages).singleElement().isInstanceOf(HttpResponse.class);
    assertThat(upstreamChannel.isOpen()).isFalse();
    // the response of the upstream, read while the 413 is pending; a closed embedded channel
    // keeps it in its inbound queue, released at the tear down
    FullHttpResponse late =
        new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
    HttpUtil.setContentLength(late, 0);
    upstreamChannel.pipeline().fireChannelRead(late);
    assertThat(held.messages).singleElement().isInstanceOf(HttpResponse.class);
    assertThat(channel.isOpen()).isTrue();
    held.complete();
    assertThat(channel.isOpen()).isFalse();
    HttpResponse response = channel.readOutbound();
    assertThat(response.status()).isEqualTo(HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE);
    assertThat(response.headers().get(HttpHeaderNames.CONNECTION))
        .isEqualTo(HttpHeaderValues.CLOSE.toString());
    ReferenceCountUtil.release(response);
    assertThat((Object) channel.readOutbound()).isNull();
    assertThat(forwarded).containsExactly("head", "content:" + (LIMIT - 1));
    assertThat(requestLog.outcomes()).containsExactly(RequestOutcome.REQUEST_TOO_LARGE);
  }

  /// A `Content-Length` over the limit connects no upstream
  @Test
  void contentLengthOverTheLimitConnectsNoUpstream() {
    channel = upstreamPipeline();
    HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/");
    HttpUtil.setContentLength(request, LIMIT + 1);
    // in one read, as the codec passes on what it decoded from one buffer: the rest after the
    // refusal is dropped
    channel.writeInbound(request, content(LIMIT + 1, true));
    assertThat(upstreamChannel).isNull();
    assertThat(readStatus()).isEqualTo(HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE);
    assertThat(channel.isOpen()).isFalse();
    assertThat(requestLog.outcomes()).containsExactly(RequestOutcome.REQUEST_TOO_LARGE);
  }

  /// A chunked body that grows over the limit before the upstream answered: the upstream got the
  /// part within the limit, never the last chunk, and is closed; the client gets 413
  @Test
  void chunkedOverTheLimitBeforeTheResponseIs413() {
    channel = upstreamPipeline();
    channel.writeInbound(chunkedPost(), content(LIMIT - 1, false));
    channel.writeInbound(content(2, false), content(1, true));
    assertThat(forwarded).containsExactly("head", "content:" + (LIMIT - 1));
    assertThat(upstreamChannel.isOpen()).isFalse();
    assertThat(readStatus()).isEqualTo(HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE);
    assertThat((Object) channel.readOutbound()).isNull();
    assertThat(channel.isOpen()).isFalse();
    assertThat(requestLog.outcomes()).containsExactly(RequestOutcome.REQUEST_TOO_LARGE);
  }

  /// The upstream answered early, so a 413 would corrupt the response: the connection is closed,
  /// the request logged as too large
  @Test
  void chunkedOverTheLimitAfterTheResponseStartedCloses() {
    channel = upstreamPipeline();
    channel.writeInbound(chunkedPost());
    channel.writeInbound(content(LIMIT, false));
    HttpResponse early = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
    HttpUtil.setTransferEncodingChunked(early, true);
    upstreamChannel.writeInbound(early);
    // ForwardHandler writes the head without a flush, flushed here to read it
    channel.flush();
    assertThat(readStatus()).isEqualTo(HttpResponseStatus.OK);
    channel.writeInbound(content(1, false), content(1, true));
    assertThat((Object) channel.readOutbound()).isNull();
    assertThat(channel.isOpen()).isFalse();
    assertThat(forwarded).containsExactly("head", "content:" + LIMIT);
    assertThat(requestLog.outcomes()).containsExactly(RequestOutcome.REQUEST_TOO_LARGE);
  }

  /// Without a [RequestLoggingHandler], e.g. in a pipeline of a test, the 413 is sent
  @Test
  void withoutRequestLogTheBodyOverTheLimitIs413() {
    channel = new EmbeddedChannel(new RequestBodyLimitHandler(LIMIT));
    HttpRequest request = chunkedPost();
    channel.writeInbound(request);
    assertThat((Object) channel.readInbound()).isSameAs(request);
    channel.writeInbound(content(LIMIT + 1, true));
    assertThat((Object) channel.readInbound()).isNull();
    assertThat(readStatus()).isEqualTo(HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE);
    assertThat(channel.isOpen()).isFalse();
  }

  /// The count starts again with every request: two bodies of the limit on one connection pass
  @Test
  void everyRequestCountsFromZero() {
    channel = new EmbeddedChannel(new RequestBodyLimitHandler(LIMIT));
    channel.writeInbound(chunkedPost());
    channel.writeInbound(content(LIMIT, true));
    channel.writeInbound(chunkedPost());
    channel.writeInbound(content(LIMIT, true));
    assertThat(channel.inboundMessages()).hasSize(4);
    assertThat((Object) channel.readOutbound()).isNull();
  }

  /// Holds the writes to the client of [#channel] from now on, as a client that does not read yet
  private HeldWrites holdWrites() {
    HeldWrites held = new HeldWrites();
    channel.pipeline().addFirst(held);
    return held;
  }

  /// Keeps every write and its promise pending until [#complete]
  static final class HeldWrites extends ChannelOutboundHandlerAdapter {

    final List<Object> messages = new ArrayList<>();
    final List<ChannelPromise> promises = new ArrayList<>();
    ChannelHandlerContext ctx;

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
      this.ctx = ctx;
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
      messages.add(msg);
      promises.add(promise);
    }

    /// The held bytes as text, the messages stay held
    String text() {
      StringBuilder sb = new StringBuilder();
      for (Object msg : messages) {
        sb.append(((ByteBuf) msg).toString(StandardCharsets.US_ASCII));
      }
      return sb.toString();
    }

    /// Passes the held writes on, which completes their promises
    void complete() {
      for (int i = 0; i < messages.size(); i++) {
        ctx.write(messages.get(i), promises.get(i));
      }
      messages.clear();
      promises.clear();
      ctx.flush();
    }
  }

  /// Replaces the proxy and the channel by ones with the limit, `0` is the default
  private void useLimit(long maxRequestBodyBytes) {
    ProxyConfig config =
        CompleteTest.COMMON_CONFIG.toBuilder()
            .listen(
                CompleteTest.COMMON_CONFIG.listen().toBuilder()
                    .connection(
                        ConnectionConfig.DEFAULT.toBuilder()
                            .maxRequestBodyBytes(maxRequestBodyBytes)
                            .build())
                    .build())
            .build();
    proxy = new Proxy(config, requestLog);
    channel =
        new EmbeddedChannel(
            new ChannelInitializer<EmbeddedChannel>() {
              @Override
              protected void initChannel(EmbeddedChannel ch) {
                ch.pipeline().addLast(TestTls.HANDLER, proxy.newHttpServerCodec());
                proxy.addHttpHandlers(ch.pipeline());
              }
            });
  }

  /// A `POST` to example.com with a body of the size, sent with `Content-Length`
  private static String post(int bodyBytes) {
    return "POST / HTTP/1.1\r\nHost: example.com\r\nContent-Length: "
        + bodyBytes
        + "\r\n\r\n"
        + "a".repeat(bodyBytes);
  }

  /// One chunk of the size in the chunked transfer coding
  private static String chunk(int bytes) {
    return Integer.toHexString(bytes) + "\r\n" + "a".repeat(bytes) + "\r\n";
  }

  /// Sends the bytes and returns everything written back
  private String send(String request) {
    channel.writeInbound(Unpooled.copiedBuffer(request, StandardCharsets.US_ASCII));
    return readOutboundText();
  }

  /// Everything written back so far
  private String readOutboundText() {
    StringBuilder sb = new StringBuilder();
    ByteBuf buf;
    while ((buf = channel.readOutbound()) != null) {
      sb.append(buf.toString(StandardCharsets.US_ASCII));
      buf.release();
    }
    return sb.toString();
  }

  /// Count per outcome label value of the static site
  private Map<String, Long> outcomeCounts() {
    Map<String, Long> counts = new TreeMap<>();
    proxy.metrics().requestOutcomeCounter.collect().getDataPoints().stream()
        .filter(p -> "example.com".equals(p.getLabels().get("ingress")))
        .forEach(p -> counts.put(p.getLabels().get("outcome"), (long) p.getValue()));
    return counts;
  }

  /// The ingress handlers around the limit as [Proxy#addHttpHandlers] orders them, with a
  /// [DownstreamHandler] whose upstream records what it gets in [#forwarded]
  private EmbeddedChannel upstreamPipeline() {
    ProxyMetrics metrics = new ProxyMetrics();
    return new EmbeddedChannel(
        TestTls.HANDLER,
        new RequestLoggingHandler(metrics, requestLog.plainText()),
        new IngressTimeoutHandler(ConnectionConfig.DEFAULT, metrics),
        new RequestBodyLimitHandler(LIMIT),
        new DownstreamHandler(new RecordingUpstream(metrics), metrics),
        new ExceptionHandler(metrics));
  }

  private static HttpRequest chunkedPost() {
    HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/");
    HttpUtil.setTransferEncodingChunked(request, true);
    return request;
  }

  private static HttpContent content(int bytes, boolean last) {
    ByteBuf buf = Unpooled.wrappedBuffer(new byte[bytes]);
    return last ? new DefaultLastHttpContent(buf) : new DefaultHttpContent(buf);
  }

  /// The status of the next response written to the client
  private HttpResponseStatus readStatus() {
    HttpResponse response = channel.readOutbound();
    try {
      return response.status();
    } finally {
      ReferenceCountUtil.release(response);
    }
  }

  /// Connects an embedded upstream channel that records what it gets and forwards what it
  /// receives to the client, see [FlowAndExceptionTest]
  class RecordingUpstream implements Upstream {

    private final ProxyMetrics metrics;

    RecordingUpstream(ProxyMetrics metrics) {
      this.metrics = metrics;
    }

    @Override
    public Future<Channel> connect(ChannelHandlerContext downstreamContext) {
      Promise<Channel> promise = downstreamContext.executor().newPromise();
      upstreamChannel =
          new EmbeddedChannel(
              new ChannelOutboundHandlerAdapter() {
                @Override
                public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise p)
                    throws Exception {
                  if (msg instanceof HttpRequest) {
                    forwarded.add("head");
                  }
                  if (msg instanceof LastHttpContent) {
                    forwarded.add("last");
                  } else if (msg instanceof HttpContent content) {
                    forwarded.add("content:" + content.content().readableBytes());
                  }
                  super.write(ctx, msg, p);
                }
              },
              new ForwardHandler(downstreamContext.channel(), metrics, "upstream"));
      promise.setSuccess(upstreamChannel);
      return promise;
    }
  }
}
