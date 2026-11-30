package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/// A body in a `GET`, `HEAD` or `DELETE` request is refused, see [RequestBodyNotAllowedHandler].
/// Runs as bytes through the TLS listener's codec of [Proxy#newHttpServerCodec] and the handlers
/// of [Proxy#addHttpHandlers] with the static site example.com of [CompleteTest#COMMON_CONFIG];
/// that no upstream is connected runs on a pipeline with a [DownstreamHandler].
///
/// @author Jens Wilke
class RequestBodyNotAllowedTest {

  static final String STATIC_CONTENT = "a test response";

  final RequestLogCapture requestLog = new RequestLogCapture();
  final Proxy proxy = new Proxy(CompleteTest.COMMON_CONFIG, requestLog);
  final EmbeddedChannel channel =
      new EmbeddedChannel(
          new ChannelInitializer<EmbeddedChannel>() {
            @Override
            protected void initChannel(EmbeddedChannel ch) {
              ch.pipeline().addLast(TestTls.HANDLER, proxy.newHttpServerCodec());
              proxy.addHttpHandlers(ch.pipeline());
            }
          });

  @AfterEach
  void tearDown() {
    channel.finishAndReleaseAll();
    proxy.shutdown();
  }

  /// Each method with a body of 3 bytes, by length and chunked: 400 with `Connection: close`, the
  /// site does not answer, the connection is closed, logged as completed by the edge
  @ParameterizedTest
  @CsvSource({
    "GET, false",
    "GET, true",
    "HEAD, false",
    "HEAD, true",
    "DELETE, false",
    "DELETE, true"
  })
  void bodyIsRefusedWith400(String method, boolean chunked) {
    String response = send(withBody(method, chunked));
    assertThat(response).startsWith("HTTP/1.1 400 Bad Request\r\n").doesNotContain(STATIC_CONTENT);
    assertThat(response.toLowerCase(Locale.ROOT)).contains("\r\nconnection: close\r\n");
    assertThat(channel.isOpen()).isFalse();
    assertThat(requestLog.lines())
        .singleElement()
        .asString()
        .contains("\"" + OtelLogFields.HTTP_REQUEST_METHOD + "\":\"" + method + "\"")
        .contains("\"" + OtelLogFields.HTTP_RESPONSE_STATUS_CODE + "\":400")
        .contains(
            "\""
                + SensepitchLogFields.REQUEST_OUTCOME
                + "\":\""
                + RequestOutcome.COMPLETED.value()
                + "\"")
        .contains(
            "\""
                + SensepitchLogFields.RESPONSE_SOURCE
                + "\":\""
                + ResponseSource.EDGE.value()
                + "\"");
    assertThat(outcomeCounts()).isEqualTo(Map.of("completed", 1L));
  }

  /// `Content-Length: 0` is no body, the request is served
  @ParameterizedTest
  @ValueSource(strings = {"GET", "HEAD", "DELETE"})
  void contentLengthZeroPasses(String method) {
    String response =
        send(method + " / HTTP/1.1\r\nHost: example.com\r\nContent-Length: 0\r\n\r\n");
    assertThat(response).startsWith("HTTP/1.1 200 OK\r\n");
    assertThat(channel.isOpen()).isTrue();
  }

  /// A `GET` without a body is served, the connection stays open
  @Test
  void getWithoutBodyPasses() {
    String response = send("GET / HTTP/1.1\r\nHost: example.com\r\n\r\n");
    assertThat(response).startsWith("HTTP/1.1 200 OK\r\n").endsWith(STATIC_CONTENT);
    assertThat(channel.isOpen()).isTrue();
  }

  /// Other methods may carry a body, by length and chunked
  @ParameterizedTest
  @CsvSource({"POST, false", "POST, true", "PUT, false", "PATCH, true"})
  void bodyOfOtherMethodsPasses(String method, boolean chunked) {
    String response = send(withBody(method, chunked));
    assertThat(response).startsWith("HTTP/1.1 200 OK\r\n").endsWith(STATIC_CONTENT);
    assertThat(outcomeCounts()).isEqualTo(Map.of("completed", 1L));
  }

  /// The refusal is terminal: while the 400 is still being written, the body of the refused
  /// request and a pipelined request read with it reach no site, there is one response and the
  /// close follows the write
  @Test
  void pipelinedRequestAfterTheRefusalIsDropped() {
    RequestBodyLimitTest.HeldWrites held = new RequestBodyLimitTest.HeldWrites();
    channel.pipeline().addFirst(held);
    send(withBody("GET", true) + "GET / HTTP/1.1\r\nHost: example.com\r\n\r\n");
    assertThat(held.text()).startsWith("HTTP/1.1 400 ").doesNotContain("HTTP/1.1 200");
    assertThat(channel.isOpen()).isTrue();
    assertThat(channel.pipeline().get(RequestBodyNotAllowedHandler.class)).isNull();
    held.complete();
    assertThat(channel.isOpen()).isFalse();
    assertThat(readOutboundText()).startsWith("HTTP/1.1 400 ").doesNotContain(STATIC_CONTENT);
    assertThat(outcomeCounts()).isEqualTo(Map.of("completed", 1L));
  }

  /// The refused request connects no upstream, its body is released
  @Test
  void refusedRequestConnectsNoUpstream() {
    ProxyMetrics metrics = new ProxyMetrics();
    AtomicInteger connects = new AtomicInteger();
    Upstream upstream =
        ctx -> {
          connects.incrementAndGet();
          return ctx.executor().newFailedFuture(new AssertionError("no upstream expected"));
        };
    RequestBodyLimitTest.HeldWrites held = new RequestBodyLimitTest.HeldWrites();
    EmbeddedChannel pipeline =
        new EmbeddedChannel(
            held,
            TestTls.HANDLER,
            new RequestLoggingHandler(metrics, requestLog.plainText()),
            new IngressTimeoutHandler(ConnectionConfig.DEFAULT, metrics),
            new RequestBodyNotAllowedHandler(),
            new DownstreamHandler(upstream, metrics),
            new ExceptionHandler(metrics));
    HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.DELETE, "/");
    HttpUtil.setContentLength(request, 3);
    HttpContent body = new DefaultLastHttpContent(Unpooled.wrappedBuffer(new byte[3]));
    pipeline.writeInbound(request, body);
    assertThat(connects).hasValue(0);
    assertThat(body.refCnt()).isZero();
    held.complete();
    assertThat(pipeline.isOpen()).isFalse();
    assertThat(requestLog.outcomes()).containsExactly(RequestOutcome.COMPLETED);
    pipeline.finishAndReleaseAll();
  }

  /// A request to example.com with a 3-byte body, with `Content-Length` or chunked
  private static String withBody(String method, boolean chunked) {
    String head = method + " / HTTP/1.1\r\nHost: example.com\r\n";
    if (chunked) {
      return head + "Transfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n0\r\n\r\n";
    }
    return head + "Content-Length: 3\r\n\r\nabc";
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
}
