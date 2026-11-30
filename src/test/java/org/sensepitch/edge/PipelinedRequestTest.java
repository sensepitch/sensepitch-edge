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
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/// A request head pipelined behind an exchange that is still in progress, sent as bytes through
/// the codec of [Proxy#newHttpServerCodec] and the handlers of [Proxy#addHttpHandlers]. Only the
/// upstreams of the sites are replaced, by a recording [Upstream] in the [SiteSelector] of the
/// production [SiteSelectorHandler], so the routing, the protection and the unserviced host
/// handling see the pipelined head as in production. The [RequestLoggingHandler] refuses the head
/// before any of them, see its class doc.
///
/// @author Jens Wilke
class PipelinedRequestTest {

  static final String SITE = "example.com";

  /// Route of the site's default upstream, `/1` is routed here
  static final String DEFAULT_ROUTE = "/*";

  /// Route of the path upstream, `/2` is routed here
  static final String PATH_ROUTE = "/2*";

  static final ProxyConfig CONFIG =
      CompleteTest.COMMON_CONFIG.toBuilder()
          .sites(
              Map.of(
                  SITE,
                  SiteConfig.builder()
                      .upstream(UpstreamConfig.builder().target("upstream.test:80").build())
                      .paths(
                          Map.of(
                              PATH_ROUTE,
                              PathRouteConfig.builder()
                                  .upstream(
                                      UpstreamConfig.builder().target("upstream.test:80").build())
                                  .build()))
                      .protection(ProtectionConfig.builder().disable(true).build())
                      .build(),
                  "withprotection.com",
                  SiteConfig.builder()
                      .upstream(UpstreamConfig.builder().target("upstream.test:80").build())
                      .build()))
          .build();

  final RequestLogCapture requestLog = new RequestLogCapture();
  final Proxy proxy = new Proxy(CONFIG, requestLog);

  /// Keeps the writes to the client pending while holding, placed first in the pipeline
  final FlowAndExceptionTest.HeldWrites heldWrites = new FlowAndExceptionTest.HeldWrites();

  /// The upstream channels in the order they were connected
  final List<EmbeddedChannel> upstreams = new ArrayList<>();

  /// What the upstreams got, in order: the request target of a head, `last` for the last content
  final List<String> forwarded = new ArrayList<>();

  EmbeddedChannel channel;

  @BeforeEach
  void setUp() {
    Upstream recording = new RecordingUpstream();
    SiteSelector selector =
        new SiteSelector(
            proxy,
            proxy.state().config(),
            new UpstreamRegistry((name, cfg) -> recording, null),
            new ConfigFiles());
    channel =
        new EmbeddedChannel(
            new ChannelInitializer<EmbeddedChannel>() {
              @Override
              protected void initChannel(EmbeddedChannel ch) {
                ch.pipeline().addLast(heldWrites, TestTls.HANDLER, proxy.newHttpServerCodec());
                proxy.addHttpHandlers(ch.pipeline());
                ch.pipeline()
                    .replace(
                        "siteSelector", "siteSelector", new SiteSelectorHandler(() -> selector));
              }
            });
  }

  @AfterEach
  void tearDown() {
    channel.finishAndReleaseAll();
    upstreams.forEach(EmbeddedChannel::finishAndReleaseAll);
    proxy.shutdown();
  }

  /// A head pipelined while the edge waits for the upstream, for the same site, another route, a
  /// site with protection or a host the edge does not serve, is refused with one 400 before it
  /// is routed: it opens no upstream connection, the first upstream is closed, and the exchange
  /// is logged once, as the first request with its route.
  @ParameterizedTest
  @ValueSource(strings = {SITE, "withprotection.com", "unserviced-domain.com", "unknown.test"})
  void pipelinedHeadWhileWaitingIsRefusedBeforeRouting(String host) {
    channel.writeInbound(ascii(get("/1", SITE) + get("/2", host)));
    String response = readAll();
    assertThat(response).startsWith("HTTP/1.1 400 another request is unexpected\r\n");
    assertThat(response.toLowerCase(Locale.ROOT)).contains("\r\nconnection: close\r\n");
    assertThat(response.split("HTTP/1.1 ", -1)).hasSize(2);
    assertThat(channel.isOpen()).isFalse();
    assertThat(forwarded).containsExactly("/1", "last");
    assertThat(upstreams).hasSize(1);
    assertThat(upstreams.get(0).isOpen()).isFalse();
    assertLoggedOnce(400, "waiting", RequestOutcome.COMPLETED);
  }

  /// A head pipelined after the response started cannot be answered: the connection is closed
  /// after the bytes of the first response that were out, nothing else is written
  @ParameterizedTest
  @ValueSource(strings = {SITE, "withprotection.com"})
  void pipelinedHeadWhileRespondingCloses(String host) {
    channel.writeInbound(ascii(get("/1", SITE)));
    HttpResponse head = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
    HttpUtil.setTransferEncodingChunked(head, true);
    upstreams.get(0).writeInbound(head);
    channel.flush();
    channel.writeInbound(ascii(get("/2", host)));
    String response = readAll();
    assertThat(response).startsWith("HTTP/1.1 200 OK\r\n");
    assertThat(response.split("HTTP/1.1 ", -1)).hasSize(2);
    assertThat(channel.isOpen()).isFalse();
    assertThat(forwarded).containsExactly("/1", "last");
    assertThat(upstreams).hasSize(1);
    assertThat(upstreams.get(0).isOpen()).isFalse();
    assertLoggedOnce(499, "responding", RequestOutcome.CLIENT_ABORTED);
  }

  /// The refused head, its body and every later message are released, not passed on. The 400 is
  /// held, so the connection stays open while they arrive.
  @Test
  void refusedMessagesAreReleased() {
    heldWrites.holding = true;
    channel.writeInbound(ascii(get("/1", SITE)));
    HttpRequest pipelined = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/2");
    pipelined.headers().set(HttpHeaderNames.HOST, SITE);
    HttpUtil.setTransferEncodingChunked(pipelined, true);
    DefaultHttpContent content = new DefaultHttpContent(Unpooled.copiedBuffer(new byte[3]));
    LastHttpContent last = new DefaultLastHttpContent(Unpooled.copiedBuffer(new byte[2]));
    HttpRequest third = head("/3");
    // the codec passes on messages that are no bytes
    channel.writeInbound(pipelined, content, last, third, LastHttpContent.EMPTY_LAST_CONTENT);
    assertThat(content.refCnt()).isZero();
    assertThat(last.refCnt()).isZero();
    assertThat(forwarded).containsExactly("/1", "last");
    assertThat(upstreams).hasSize(1);
    RequestLoggingHandler handler = channel.pipeline().get(RequestLoggingHandler.class);
    // the exchange is logged when the 400 is written
    assertThat(handler.request().uri()).isEqualTo("/1");
    assertThat(handler.requestBodyBytes()).isZero();
    assertThat(requestLog.lines()).isEmpty();
    heldWrites.succeed();
    assertThat(readAll()).startsWith("HTTP/1.1 400 ");
    assertThat(channel.isOpen()).isFalse();
    assertLoggedOnce(400, "waiting", RequestOutcome.COMPLETED);
  }

  /// Keep-alive requests one after the other are each routed, forwarded and logged
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void keepAliveRequestsAreEachRouted(boolean heldLastWrite) {
    channel.writeInbound(ascii(get("/1", SITE)));
    heldWrites.holding = heldLastWrite;
    upstreams.get(0).writeInbound(okResponse());
    heldWrites.holding = false;
    // with the last write of /1 pending, /2 logs /1 and starts its own exchange
    channel.writeInbound(ascii(get("/2", SITE)));
    upstreams.get(1).writeInbound(okResponse());
    heldWrites.succeed();
    String response = readAll();
    assertThat(response.split("HTTP/1.1 200 OK\r\n", -1)).hasSize(3);
    assertThat(channel.isOpen()).isTrue();
    assertThat(forwarded).containsExactly("/1", "last", "/2", "last");
    assertThat(requestLog.lines()).hasSize(2);
    assertThat(requestLog.lines().get(0)).contains(route(DEFAULT_ROUTE), path("/1"));
    assertThat(requestLog.lines().get(1)).contains(route(PATH_ROUTE), path("/2"));
    assertCounts(2, 0);
  }

  /// Without a [RequestLoggingHandler] in front, e.g. in a test pipeline, the [DownstreamHandler]
  /// refuses the pipelined head itself
  @Test
  void withoutRequestLogTheDownstreamHandlerRefuses() {
    EmbeddedChannel plain =
        new EmbeddedChannel(new DownstreamHandler(new RecordingUpstream(), proxy.metrics()));
    try {
      plain.writeInbound(head("/1"), LastHttpContent.EMPTY_LAST_CONTENT);
      HttpRequest pipelined = head("/2");
      plain.writeInbound(pipelined, LastHttpContent.EMPTY_LAST_CONTENT);
      HttpResponse response = plain.readOutbound();
      assertThat(response.status().code()).isEqualTo(400);
      ReferenceCountUtil.release(response);
      assertThat(plain.isOpen()).isFalse();
      assertThat(forwarded).containsExactly("/1", "last");
      assertThat(upstreams.get(0).isOpen()).isFalse();
    } finally {
      plain.finishAndReleaseAll();
    }
  }

  /// Without a [DownstreamHandler] the pipelined head is passed on unchanged, a handler further in
  /// refuses it, and it does not replace the exchange
  @Test
  void withoutDownstreamHandlerThePipelinedHeadIsPassedOn() {
    RequestLoggingHandler handler =
        new RequestLoggingHandler(proxy.metrics(), requestLog.plainText());
    EmbeddedChannel plain = new EmbeddedChannel(TestTls.HANDLER, handler);
    try {
      HttpRequest pipelined = head("/2");
      plain.writeInbound(head("/1"), LastHttpContent.EMPTY_LAST_CONTENT, pipelined);
      assertThat(plain.inboundMessages()).hasSize(3).last().isSameAs(pipelined);
      assertThat(handler.request().uri()).isEqualTo("/1");
    } finally {
      plain.finishAndReleaseAll();
    }
  }

  private static HttpRequest head(String uri) {
    HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, uri);
    request.headers().set(HttpHeaderNames.HOST, SITE);
    return request;
  }

  /// One line for `/1` with its route, `status` and `outcome`, the refused head counted once as
  /// another request in `phase`, and nothing left in flight
  private void assertLoggedOnce(int status, String phase, RequestOutcome outcome) {
    assertThat(requestLog.lines())
        .singleElement()
        .asString()
        .contains(path("/1"), route(DEFAULT_ROUTE))
        .contains("\"" + OtelLogFields.HTTP_RESPONSE_STATUS_CODE + "\":" + status)
        .contains("\"" + SensepitchLogFields.REQUEST_OUTCOME + "\":\"" + outcome.value() + "\"");
    ProxyMetrics metrics = proxy.metrics();
    assertThat(
            metrics
                .ingressErrorCounter
                .labelValues(SITE, phase, ProxyMetrics.IngressErrorType.ANOTHER_REQUEST.label)
                .get())
        .isEqualTo(1);
    assertCounts(1, 1);
  }

  /// Checks the started requests and the ingress errors in total, that nothing is in flight and
  /// the request log had no error
  private void assertCounts(int started, int errors) {
    ProxyMetrics metrics = proxy.metrics();
    assertThat(metrics.ingressRequestsStarted.labelValues(SITE).get()).isEqualTo(started);
    assertThat(
            metrics.ingressErrorCounter.collect().getDataPoints().stream()
                .mapToDouble(p -> p.getValue())
                .sum())
        .isEqualTo(errors);
    assertThat(metrics.ingressRequestsInFlight()).isZero();
    assertThat(metrics.upstreamRequestsInFlight()).isEmpty();
    assertThat(metrics.requestLogErrorCounter.get()).isZero();
  }

  private static String route(String route) {
    return "\"" + OtelLogFields.HTTP_ROUTE + "\":\"" + route + "\"";
  }

  private static String path(String path) {
    return "\"" + OtelLogFields.URL_PATH + "\":\"" + path + "\"";
  }

  private static String get(String uri, String host) {
    return "GET " + uri + " HTTP/1.1\r\nHost: " + host + "\r\n\r\n";
  }

  private static ByteBuf ascii(String text) {
    return Unpooled.copiedBuffer(text, StandardCharsets.US_ASCII);
  }

  private static Object[] okResponse() {
    HttpResponse response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
    HttpUtil.setContentLength(response, 0);
    return new Object[] {response, LastHttpContent.EMPTY_LAST_CONTENT};
  }

  /// Everything written to the client so far
  private String readAll() {
    channel.flush();
    StringBuilder sb = new StringBuilder();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        sb.append(buf.toString(StandardCharsets.US_ASCII));
      }
      ReferenceCountUtil.release(msg);
    }
    return sb.toString();
  }

  /// Connects an embedded upstream channel that records what it gets and forwards what it reads
  /// to the client, as [DefaultUpstream] does with its [ForwardHandler]
  class RecordingUpstream implements Upstream {

    @Override
    public String name() {
      return "upstream";
    }

    @Override
    public String target() {
      return "upstream.test:80";
    }

    @Override
    public Future<Channel> connect(ChannelHandlerContext downstreamContext) {
      Promise<Channel> promise = downstreamContext.executor().newPromise();
      EmbeddedChannel upstream =
          new EmbeddedChannel(
              new ChannelOutboundHandlerAdapter() {
                @Override
                public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise p) {
                  if (msg instanceof HttpRequest request) {
                    forwarded.add(request.uri());
                  }
                  if (msg instanceof LastHttpContent) {
                    forwarded.add("last");
                  }
                  ReferenceCountUtil.release(msg);
                  p.setSuccess();
                }
              },
              new ForwardHandler(downstreamContext.channel(), proxy.metrics(), name()));
      upstreams.add(upstream);
      promise.setSuccess(upstream);
      return promise;
    }
  }
}
