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
import io.netty.handler.codec.DecoderResult;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.InvalidChunkTerminationException;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http.TooLongHttpHeaderException;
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

/// Requests the HTTP codec cannot decode, sent as bytes through the codec of
/// [Proxy#newHttpServerCodec] and the handlers of [Proxy#addHttpHandlers], see
/// [DecoderFailureHandler]. The codec has the default limits of [ConnectionConfig#DEFAULT], 4096
/// bytes for the request line and 8192 for the header, unless a test configures others. What an
/// upstream gets of a body the codec cannot decode runs on the same codec in front of a
/// [DownstreamHandler] whose upstream records what is forwarded, see [#upstreamPipeline()].
///
/// @author Jens Wilke
class DecoderFailureHandlerTest {

  /// Above the default header limit of the codec, 8192 bytes
  static final int TOO_LARGE_HEADER_BYTES = 9000;

  /// Just below the default header limit of the codec, with the host header
  static final int WITHIN_LIMIT_HEADER_BYTES = 8000;

  /// Above the default request line limit of the codec, 4096 bytes
  static final int TOO_LONG_URI_BYTES = 5000;

  final RequestLogCapture requestLog = new RequestLogCapture();
  Proxy proxy = new Proxy(CompleteTest.COMMON_CONFIG, requestLog);
  EmbeddedChannel channel = tlsChannel();

  /// The TLS listener's pipeline of the current [#proxy]
  private EmbeddedChannel tlsChannel() {
    return new EmbeddedChannel(
        new ChannelInitializer<EmbeddedChannel>() {
          @Override
          protected void initChannel(EmbeddedChannel ch) {
            ch.pipeline().addLast(TestTls.HANDLER, proxy.newHttpServerCodec());
            proxy.addHttpHandlers(ch.pipeline());
          }
        });
  }

  /// Replaces the proxy and the channel by ones with the limits, `listen.httpsPort` 443
  private void useLimits(int maxInitialLineLength, int maxHeaderSize, boolean plain) {
    channel.finishAndReleaseAll();
    proxy.shutdown();
    ProxyConfig config =
        CompleteTest.COMMON_CONFIG.toBuilder()
            .listen(
                CompleteTest.COMMON_CONFIG.listen().toBuilder()
                    .httpsPort(443)
                    .connection(
                        ConnectionConfig.DEFAULT.toBuilder()
                            .maxInitialLineLength(maxInitialLineLength)
                            .maxHeaderSize(maxHeaderSize)
                            .build())
                    .build())
            .build();
    proxy = new Proxy(config, requestLog);
    channel =
        plain
            ? new EmbeddedChannel(
                new ChannelInitializer<EmbeddedChannel>() {
                  @Override
                  protected void initChannel(EmbeddedChannel ch) {
                    proxy.addPlainHttpHandlers(ch.pipeline());
                  }
                })
            : tlsChannel();
  }

  /// What the upstream of [#upstreamPipeline()] got, in order: `head`, `content:<bytes>`, `last`
  final List<String> forwarded = new ArrayList<>();

  EmbeddedChannel upstreamChannel;

  @AfterEach
  void tearDown() {
    channel.finishAndReleaseAll();
    if (upstreamChannel != null) {
      upstreamChannel.finishAndReleaseAll();
    }
    proxy.shutdown();
  }

  @Test
  void rejectsFailedRequestBeforeAccessIsLost() {
    EmbeddedChannel handlerChannel = new EmbeddedChannel(new DecoderFailureHandler());
    DefaultFullHttpRequest request =
        new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/") {
          @Override
          public DecoderResult decoderResult() {
            assertThat(refCnt()).as("request references while reading decoder result").isPositive();
            return super.decoderResult();
          }
        };
    request.setDecoderResult(DecoderResult.failure(new TooLongHttpHeaderException()));
    try {
      assertThat(handlerChannel.writeInbound(request)).isFalse();
      assertThat(request.refCnt()).isZero();
      FullHttpResponse response = handlerChannel.readOutbound();
      try {
        assertThat(response.status()).isEqualTo(HttpResponseStatus.REQUEST_HEADER_FIELDS_TOO_LARGE);
      } finally {
        response.release();
      }
    } finally {
      handlerChannel.finishAndReleaseAll();
    }
  }

  @Test
  void tooLargeHeaderIs431() {
    String response = send(request("/", "X-Large: " + "a".repeat(TOO_LARGE_HEADER_BYTES) + "\r\n"));
    assertThat(response).startsWith("HTTP/1.1 431 Request Header Fields Too Large\r\n");
    assertRejected(response, 431, RequestOutcome.REQUEST_TOO_LARGE);
  }

  @Test
  void tooLongRequestLineIs414() {
    String response = send(request("/" + "a".repeat(TOO_LONG_URI_BYTES), ""));
    assertThat(response).startsWith("HTTP/1.1 414 Request-URI Too Long\r\n");
    assertRejected(response, 414, RequestOutcome.REQUEST_TOO_LARGE);
  }

  /// Another decoder failure, here an unknown protocol version, keeps the outcome of an edge
  /// rejection
  @Test
  void malformedRequestIs400() {
    String response = send("GET / HTTX/1.1\r\nHost: example.com\r\n\r\n");
    assertThat(response).startsWith("HTTP/1.1 400 Bad Request\r\n");
    assertThat(response).containsIgnoringCase("strict-transport-security: max-age=31536000\r\n");
    assertRejected(response, 400, RequestOutcome.COMPLETED);
  }

  /// A header just below the limit passes, is answered by the site and keeps the connection open
  @Test
  void requestWithinTheLimitsIsAnswered() {
    String response =
        send(request("/", "X-Large: " + "a".repeat(WITHIN_LIMIT_HEADER_BYTES) + "\r\n"));
    assertThat(response).startsWith("HTTP/1.1 200 OK\r\n").endsWith("a test response");
    assertThat(channel.isOpen()).isTrue();
    assertLogged(200, RequestOutcome.COMPLETED);
    assertThat(outcomeCounts("example.com")).isEqualTo(Map.of("completed", 1L));
  }

  /// A raised `maxHeaderSize` lets a header above the default limit pass
  @Test
  void raisedHeaderLimitAcceptsTheLargerHeader() {
    useLimits(4096, 16384, false);
    String response = send(request("/", "X-Large: " + "a".repeat(TOO_LARGE_HEADER_BYTES) + "\r\n"));
    assertThat(response).startsWith("HTTP/1.1 200 OK\r\n").endsWith("a test response");
    assertLogged(200, RequestOutcome.COMPLETED);
  }

  /// A raised `maxInitialLineLength` lets a request line above the default limit pass
  @Test
  void raisedRequestLineLimitAcceptsTheLongerLine() {
    useLimits(8192, 8192, false);
    String response = send(request("/" + "a".repeat(TOO_LONG_URI_BYTES), ""));
    assertThat(response).startsWith("HTTP/1.1 200 OK\r\n").endsWith("a test response");
    assertLogged(200, RequestOutcome.COMPLETED);
  }

  /// A lowered `maxHeaderSize` refuses a header the default accepts
  @Test
  void loweredHeaderLimitRefusesTheHeader() {
    useLimits(4096, 1024, false);
    String response = send(request("/", "X-Large: " + "a".repeat(2000) + "\r\n"));
    assertThat(response).startsWith("HTTP/1.1 431 Request Header Fields Too Large\r\n");
    assertRejected(response, 431, RequestOutcome.REQUEST_TOO_LARGE);
  }

  /// A lowered `maxInitialLineLength` refuses a request line the default accepts
  @Test
  void loweredRequestLineLimitRefusesTheLine() {
    useLimits(100, 8192, false);
    String response = send(request("/" + "a".repeat(200), ""));
    assertThat(response).startsWith("HTTP/1.1 414 Request-URI Too Long\r\n");
    assertRejected(response, 414, RequestOutcome.REQUEST_TOO_LARGE);
  }

  /// The plain HTTP listener uses the same limits: with the defaults a 9000-byte header is
  /// undecodable and gets 400, with `maxHeaderSize` 16384 it gets the redirect
  @Test
  void plainListenerUsesTheLimits() {
    useLimits(4096, 8192, true);
    String header = "X-Large: " + "a".repeat(TOO_LARGE_HEADER_BYTES) + "\r\n";
    assertThat(send(request("/", header)))
        .startsWith("HTTP/1.1 400 Bad Request\r\n")
        .doesNotContainIgnoringCase("strict-transport-security");
    useLimits(4096, 16384, true);
    assertThat(send(request("/", header)))
        .startsWith("HTTP/1.1 308 Permanent Redirect\r\n")
        .contains("location: https://example.com/\r\n")
        // RFC 6797, section 7.2: never sent over plain HTTP
        .doesNotContainIgnoringCase("strict-transport-security");
  }

  // a body the codec cannot decode, see HttpObjectDecoder#invalidChunk

  /// A chunked request whose second chunk has a size that is no hex number. The site already
  /// answered the head, so the exchange is over: the connection is closed, no second response
  @Test
  void malformedChunkSizeAfterTheSiteAnsweredCloses() {
    String response = send(chunkedHead() + "5\r\nhello\r\nzz\r\n");
    assertThat(response).startsWith("HTTP/1.1 200 OK\r\n").endsWith("a test response");
    assertThat(response).doesNotContain("400");
    assertThat(channel.isOpen()).isFalse();
    assertLogged(200, RequestOutcome.COMPLETED);
  }

  /// A malformed chunk size: the upstream got the head and the valid chunk, never the end of the
  /// body, and the client gets one 400, then the connection is closed
  @Test
  void malformedChunkSizeIs400AndNotForwarded() {
    useUpstream();
    String response = send(chunkedHead() + "5\r\nhello\r\nzz\r\n");
    assertBodyRejected(response);
  }

  /// The codec discards what follows a malformed chunk while the client may still be sending: on a
  /// channel that can half-close, the 400 is followed by the staged close, see [LingeringClose]
  @Test
  void malformedChunkSizeLingers() {
    useUpstream(true);
    String response = send(chunkedHead() + "5\r\nhello\r\nzz\r\n");
    assertThat(response).startsWith("HTTP/1.1 400 Bad Request\r\n");
    assertThat(((HalfClosableEmbeddedChannel) channel).isOutputShutdown()).isTrue();
    assertThat(channel.isOpen()).isTrue();
    assertThat(send("more body")).isEmpty();
    assertThat(forwarded).containsExactly("head", "content:5");
  }

  /// A chunk not followed by CRLF, Netty's [InvalidChunkTerminationException]
  @Test
  void missingChunkDelimiterIs400AndNotForwarded() {
    useUpstream();
    String response = send(chunkedHead() + "5\r\nhelloXX\r\n0\r\n\r\n");
    assertBodyRejected(response);
  }

  /// A trailer field larger than the header limit, which ends the trailer section with a failure
  @Test
  void invalidTrailerIs400AndNotForwarded() {
    useUpstream();
    String response =
        send(
            chunkedHead()
                + "5\r\nhello\r\n0\r\nX-Trailer: "
                + "a".repeat(TOO_LARGE_HEADER_BYTES)
                + "\r\n\r\n");
    assertBodyRejected(response);
  }

  /// The failed content the codec passes on is released, not forwarded
  @Test
  void failedContentIsReleased() {
    useUpstream();
    channel.writeInbound(Unpooled.copiedBuffer(chunkedHead(), StandardCharsets.US_ASCII));
    LastHttpContent failed = new DefaultLastHttpContent(Unpooled.copiedBuffer(new byte[3]));
    failed.setDecoderResult(DecoderResult.failure(new InvalidChunkTerminationException()));
    // as the codec passes it on, from the handler in front of the DecoderFailureHandler
    channel.pipeline().context(IngressTimeoutHandler.class).fireChannelRead(failed);
    assertThat(failed.refCnt()).isZero();
    assertThat(forwarded).containsExactly("head");
    assertThat(readAll()).startsWith("HTTP/1.1 400 Bad Request\r\n");
    assertThat(channel.isOpen()).isFalse();
  }

  /// Without a [RequestLoggingHandler], e.g. in a pipeline of a test, the 400 is sent
  @Test
  void withoutRequestLogAFailedBodyIs400() {
    EmbeddedChannel handlerChannel = new EmbeddedChannel(new DecoderFailureHandler());
    LastHttpContent failed = new DefaultLastHttpContent();
    failed.setDecoderResult(DecoderResult.failure(new InvalidChunkTerminationException()));
    try {
      assertThat(handlerChannel.writeInbound(failed)).isFalse();
      FullHttpResponse response = handlerChannel.readOutbound();
      try {
        assertThat(response.status()).isEqualTo(HttpResponseStatus.BAD_REQUEST);
      } finally {
        response.release();
      }
      assertThat(handlerChannel.isOpen()).isFalse();
    } finally {
      handlerChannel.finishAndReleaseAll();
    }
  }

  /// The upstream answered early, so a 400 would corrupt the response: the connection is closed
  /// without a second response, the upstream never gets the end of the body
  @Test
  void malformedChunkAfterTheResponseStartedCloses() {
    useUpstream();
    send(chunkedHead() + "5\r\nhello\r\n");
    DefaultHttpResponse early =
        new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
    HttpUtil.setTransferEncodingChunked(early, true);
    upstreamChannel.writeInbound(early);
    // ForwardHandler writes the head without a flush, flushed here to read it
    channel.flush();
    String response = readAll();
    assertThat(response).startsWith("HTTP/1.1 200 OK\r\n");
    assertThat(send("zz\r\n")).isEmpty();
    assertThat(forwarded).containsExactly("head", "content:5");
    assertThat(channel.isOpen()).isFalse();
    assertThat(upstreamChannel.isOpen()).isFalse();
  }

  /// A slow client: the 400 is still being written when the upstream, which got the head and the
  /// valid chunk, answers. The upstream is dropped before the 400 is written, so its response does
  /// not follow the 400 on the wire; the connection is closed once the 400 is written.
  @Test
  void upstreamResponseDuringThe400WriteIsNotForwarded() {
    useUpstream();
    HeldWrites held = new HeldWrites();
    channel.pipeline().addFirst(held);
    channel.writeInbound(
        Unpooled.copiedBuffer(chunkedHead() + "5\r\nhello\r\nzz\r\n", StandardCharsets.US_ASCII));
    assertThat(held.promises).isNotEmpty();
    boolean upstreamOpenDuringThe400 = upstreamChannel.isOpen();
    // the response of the upstream, read while the 400 is pending; a closed embedded channel
    // keeps it in its inbound queue, released at the tear down
    FullHttpResponse late =
        new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
    HttpUtil.setContentLength(late, 0);
    upstreamChannel.pipeline().fireChannelRead(late);
    assertThat(channel.isOpen()).isTrue();
    held.complete();
    assertBodyRejected(readAll());
    assertThat(upstreamOpenDuringThe400).isFalse();
  }

  /// A valid chunked body is forwarded complete and the connection stays open
  @Test
  void validChunkedBodyIsForwarded() {
    useUpstream();
    send(chunkedHead() + "5\r\nhello\r\n3\r\nabc\r\n0\r\n\r\n");
    assertThat(forwarded).containsExactly("head", "content:5", "content:3", "last");
    assertThat(channel.isOpen()).isTrue();
  }

  private void assertBodyRejected(String response) {
    assertThat(forwarded).containsExactly("head", "content:5");
    assertThat(response).startsWith("HTTP/1.1 400 Bad Request\r\n");
    assertThat(response.split("HTTP/1.1 ", -1)).hasSize(2);
    assertThat(response.toLowerCase(Locale.ROOT)).contains("\r\nconnection: close\r\n");
    assertThat(channel.isOpen()).isFalse();
    assertThat(upstreamChannel.isOpen()).isFalse();
    assertThat(requestLog.lines()).singleElement().asString().contains(" POST / HTTP/1.1 400 ");
    assertThat(requestLog.outcomes()).containsExactly(RequestOutcome.COMPLETED);
    assertThat(requestLog.sources()).containsExactly(ResponseSource.EDGE);
  }

  static String chunkedHead() {
    return "POST / HTTP/1.1\r\nHost: example.com\r\nTransfer-Encoding: chunked\r\n\r\n";
  }

  /// Replaces the channel by the production codec in front of the request logging, the timeouts,
  /// the [DecoderFailureHandler] and a [DownstreamHandler] with a [RecordingUpstream], the order
  /// of [Proxy#addHttpHandlers]
  private void useUpstream() {
    useUpstream(false);
  }

  /// As [#useUpstream()], on a [HalfClosableEmbeddedChannel] when `halfClosable` is set
  private void useUpstream(boolean halfClosable) {
    channel.finishAndReleaseAll();
    ProxyMetrics metrics = proxy.metrics();
    EmbeddedChannel.Builder builder =
        EmbeddedChannel.builder()
            .handlers(
                TestTls.HANDLER,
                proxy.newHttpServerCodec(),
                new RequestLoggingHandler(metrics, requestLog.plainText()),
                new IngressTimeoutHandler(ConnectionConfig.DEFAULT, metrics),
                new DecoderFailureHandler(),
                new DownstreamHandler(new RecordingUpstream(metrics), metrics),
                new ExceptionHandler(metrics));
    channel = halfClosable ? new HalfClosableEmbeddedChannel(builder) : builder.build();
  }

  /// The decoder discards the head, so the request has no host: counted as a missing host
  private void assertRejected(String response, int status, RequestOutcome outcome) {
    assertThat(response.toLowerCase(Locale.ROOT)).contains("\r\nconnection: close\r\n");
    assertThat(channel.isOpen()).isFalse();
    assertLogged(status, outcome);
    assertThat(outcomeCounts(SanitizeHostHandler.MISSING_HOST))
        .isEqualTo(Map.of(outcome.value(), 1L));
  }

  /// One request log record with the status and outcome
  private void assertLogged(int status, RequestOutcome outcome) {
    assertThat(requestLog.lines())
        .singleElement()
        .asString()
        .contains("\"" + OtelLogFields.HTTP_RESPONSE_STATUS_CODE + "\":" + status)
        .contains("\"" + SensepitchLogFields.REQUEST_OUTCOME + "\":\"" + outcome.value() + "\"");
  }

  static String request(String uri, String extraHeaders) {
    return "GET " + uri + " HTTP/1.1\r\nHost: example.com\r\n" + extraHeaders + "\r\n";
  }

  /// Sends the bytes and returns everything written back
  private String send(String request) {
    channel.writeInbound(Unpooled.copiedBuffer(request, StandardCharsets.US_ASCII));
    return readAll();
  }

  /// Everything written back so far
  private String readAll() {
    StringBuilder sb = new StringBuilder();
    ByteBuf buf;
    while ((buf = channel.readOutbound()) != null) {
      sb.append(buf.toString(StandardCharsets.US_ASCII));
      buf.release();
    }
    return sb.toString();
  }

  /// Count per outcome label value of one ingress
  private Map<String, Long> outcomeCounts(String ingress) {
    Map<String, Long> counts = new TreeMap<>();
    proxy.metrics().requestOutcomeCounter.collect().getDataPoints().stream()
        .filter(p -> ingress.equals(p.getLabels().get("ingress")))
        .forEach(p -> counts.put(p.getLabels().get("outcome"), (long) p.getValue()));
    return counts;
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

    /// Completes the held writes in their order. They complete within a flush of the channel, as
    /// writes to a socket do, so a close by a listener waits until all listeners ran.
    void complete() {
      List<ChannelPromise> held = List.copyOf(promises);
      promises.clear();
      ChannelPromise flushed = ctx.newPromise();
      flushed.addListener(future -> held.forEach(ChannelPromise::setSuccess));
      ctx.writeAndFlush(Unpooled.EMPTY_BUFFER, flushed);
    }
  }

  /// Connects an embedded upstream channel that records what it gets in [#forwarded] and
  /// forwards what it receives to the client, see [FlowAndExceptionTest]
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
