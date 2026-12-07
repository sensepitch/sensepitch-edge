package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.Promise;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/// The header groups of [UpstreamHeadersConfig]: a disabled group is not sent to the upstream,
/// the request log keeps its values. The ingress handlers are the ones of
/// [Proxy#addHttpHandlers] that set or read the headers, with an upstream that records the HTTP
/// request it gets. The wiring through the configuration and a reload is tested in
/// [ConfigReloadTest#upstreamHeaderGroupSwitchedOffByReload], the crawler detection with a
/// disabled group in [KnownCrawlersBDDTest#crawlerHeadersSwitchedOff].
class UpstreamHeadersTest {

  static final KnownCrawler CRAWLER =
      new KnownCrawler("example-search", "crawler", 1, List.of("search-engine-crawler"));

  static final IpTraits TRAITS =
      IpTraits.builder().isoCountry("DE").asn(3320).crawler(CRAWLER).build();

  /// The values of every switchable header, as the edge sets them for [#TRAITS] and an admission
  static final Map<String, String> EDGE_VALUES =
      Map.ofEntries(
          Map.entry(IpTraitsHandler.COUNTRY_HEADER, "DE"),
          Map.entry(IpTraitsHandler.ASN_HEADER, "3320"),
          Map.entry(IpTraitsHandler.CRAWLER_VENDOR_HEADER, "example-search"),
          Map.entry(IpTraitsHandler.CRAWLER_LIST_HEADER, "crawler"),
          Map.entry(IpTraitsHandler.CRAWLER_TIER_HEADER, "1"),
          Map.entry(IpTraitsHandler.CRAWLER_TYPES_HEADER, "search-engine-crawler"),
          Map.entry(IpTraitsHandler.CRAWLER_MATCH_HEADER, CrawlerMatch.IP.label),
          Map.entry(Deflector.ADMISSION_TOKEN_HEADER, "Xtoken"),
          Map.entry(Deflector.ADMISSION_ORIGINAL_TOKEN_HEADER, "Xoriginal"),
          Map.entry(Deflector.ADMISSION_REVISITS_HEADER, "7"),
          Map.entry(BypassCheck.HEADER, BypassCheck.REASON_CRAWLER_IP_MATCH));

  static final String HOST = "example.com";

  /// Sent in every configuration
  static final List<String> ALWAYS_SENT =
      List.of(
          "X-Forwarded-For",
          "X-Forwarded-Proto",
          Deflector.TRAFFIC_TYPE_HEADER,
          HttpHeaderNames.HOST.toString());

  final ProxyMetrics metrics = new ProxyMetrics();
  final List<HttpRequest> forwarded = new ArrayList<>();

  /// The values of each request log record, taken while it is written, the record is reused
  final List<Map<String, Object>> logged = new ArrayList<>();

  EmbeddedChannel channel;
  EmbeddedChannel upstreamChannel;

  @AfterEach
  void finish() {
    if (channel != null) {
      channel.finishAndReleaseAll();
    }
    if (upstreamChannel != null) {
      upstreamChannel.finishAndReleaseAll();
    }
  }

  @Test
  void everyGroupIsSentByDefault() {
    assertThat(UpstreamHeadersConfig.DEFAULT.removedHeaders()).isEmpty();
    assertThat(UpstreamHeadersConfig.builder().build()).isEqualTo(UpstreamHeadersConfig.DEFAULT);
    assertThat(ProxyConfig.builder().build().upstreamHeaders())
        .as("a configuration without the key")
        .isEqualTo(UpstreamHeadersConfig.DEFAULT);
  }

  @Test
  void aMissingGroupIsRefused() {
    assertThatThrownBy(() -> UpstreamHeadersConfig.builder().crawler(null).build())
        .isInstanceOf(NullPointerException.class)
        .hasMessage("upstreamHeaders.crawler");
  }

  /// The configuration, the headers it removes
  static Stream<Arguments> groups() {
    UpstreamHeaderGroupConfig off = UpstreamHeaderGroupConfig.builder().disabled(true).build();
    var all = UpstreamHeadersConfig.builder().location(off).crawler(off).admission(off).build();
    List<String> allRemoved = new ArrayList<>(UpstreamHeadersConfig.LOCATION_HEADERS);
    allRemoved.addAll(UpstreamHeadersConfig.CRAWLER_HEADERS);
    allRemoved.addAll(UpstreamHeadersConfig.ADMISSION_HEADERS);
    return Stream.of(
        Arguments.of(UpstreamHeadersConfig.DEFAULT, List.of()),
        Arguments.of(
            UpstreamHeadersConfig.builder().location(off).build(),
            List.of(IpTraitsHandler.COUNTRY_HEADER, IpTraitsHandler.ASN_HEADER)),
        Arguments.of(
            UpstreamHeadersConfig.builder().crawler(off).build(),
            List.of(
                IpTraitsHandler.CRAWLER_VENDOR_HEADER,
                IpTraitsHandler.CRAWLER_LIST_HEADER,
                IpTraitsHandler.CRAWLER_TIER_HEADER,
                IpTraitsHandler.CRAWLER_TYPES_HEADER,
                IpTraitsHandler.CRAWLER_MATCH_HEADER)),
        Arguments.of(
            UpstreamHeadersConfig.builder().admission(off).build(),
            List.of(
                Deflector.ADMISSION_TOKEN_HEADER,
                Deflector.ADMISSION_ORIGINAL_TOKEN_HEADER,
                Deflector.ADMISSION_REVISITS_HEADER,
                BypassCheck.HEADER)),
        Arguments.of(all, allRemoved));
  }

  /// Exactly the headers of the disabled groups are missing upstream; the request log has every
  /// value, also of the headers not sent
  @ParameterizedTest
  @MethodSource("groups")
  void disabledGroupsAreNotSentButLogged(UpstreamHeadersConfig config, List<String> removed) {
    assertThat(config.removedHeaders()).containsExactlyInAnyOrderElementsOf(removed);
    startPipeline(config);
    channel.writeInbound(request(HttpMethod.GET, "/"));
    channel.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);
    respond();

    HttpHeaders sent = forwarded.getFirst().headers();
    Map<String, String> expected = new TreeMap<>(EDGE_VALUES);
    removed.forEach(expected::remove);
    assertThat(edgeValues(sent)).isEqualTo(expected);
    assertThat(ALWAYS_SENT).allSatisfy(name -> assertThat(sent.contains(name)).as(name).isTrue());
    assertLogKeepsEveryValue();
  }

  /// A request with its content in one message: the copy takes the content over and is released
  /// by the upstream write, the request of the exchange keeps the headers for the log
  @Test
  void fullRequestIsCopiedWithItsContent() {
    UpstreamHeaderGroupConfig off = UpstreamHeaderGroupConfig.builder().disabled(true).build();
    startPipeline(UpstreamHeadersConfig.builder().location(off).build());
    FullHttpRequest request =
        new DefaultFullHttpRequest(
            HttpVersion.HTTP_1_1,
            HttpMethod.POST,
            "/form",
            Unpooled.copiedBuffer("abc", StandardCharsets.US_ASCII));
    request.headers().set(HttpHeaderNames.HOST, HOST);
    request.headers().set(HttpHeaderNames.CONTENT_LENGTH, 3);
    channel.writeInbound(request);
    respond();

    assertThat(forwarded.getFirst()).isNotSameAs(request).isInstanceOf(FullHttpRequest.class);
    FullHttpRequest sent = (FullHttpRequest) forwarded.getFirst();
    assertThat(sent.method()).isEqualTo(HttpMethod.POST);
    assertThat(sent.uri()).isEqualTo("/form");
    assertThat(sent.headers().getInt(HttpHeaderNames.CONTENT_LENGTH)).isEqualTo(3);
    assertThat(sent.headers().contains(IpTraitsHandler.COUNTRY_HEADER)).isFalse();
    assertThat(sent.headers().contains(IpTraitsHandler.CRAWLER_VENDOR_HEADER)).isTrue();
    assertThat(request.headers().get(IpTraitsHandler.COUNTRY_HEADER)).isEqualTo("DE");
    assertThat(request.content().refCnt()).as("released once, by the upstream write").isZero();
    assertLogKeepsEveryValue();
  }

  /// With every group sent, the request goes upstream as it is, no copy
  @Test
  void requestIsNotCopiedWhenEveryGroupIsSent() {
    startPipeline(UpstreamHeadersConfig.DEFAULT);
    HttpRequest request = request(HttpMethod.GET, "/");
    channel.writeInbound(request);
    channel.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);
    respond();
    assertThat(forwarded.getFirst()).isSameAs(request);
  }

  private void assertLogKeepsEveryValue() {
    assertThat(logged).hasSize(1);
    assertThat(logged.getFirst())
        .isEqualTo(
            Map.ofEntries(
                Map.entry("country", "DE"),
                Map.entry("asn", "3320"),
                Map.entry("crawlerVendor", "example-search"),
                Map.entry("crawlerList", "crawler"),
                Map.entry("crawlerTier", "1"),
                Map.entry("crawlerTypes", "search-engine-crawler"),
                Map.entry("crawlerMatch", CrawlerMatch.IP.label),
                Map.entry("admissionToken", "Xtoken"),
                Map.entry("admissionOriginalToken", "Xoriginal"),
                Map.entry("admissionRevisits", 7L),
                Map.entry("bypassReason", BypassCheck.REASON_CRAWLER_IP_MATCH),
                Map.entry("trafficType", Deflector.TRAFFIC_BOT)));
  }

  /// The values of the fields this test is about, `null` values left out
  private static Map<String, Object> logValues(RequestLogInfo info) {
    Map<String, Object> values = new TreeMap<>();
    values.put("country", info.country());
    values.put("asn", info.asn());
    values.put("crawlerVendor", info.crawlerVendor());
    values.put("crawlerList", info.crawlerList());
    values.put("crawlerTier", info.crawlerTier());
    values.put("crawlerTypes", info.crawlerTypes());
    values.put("crawlerMatch", info.crawlerMatch());
    values.put("admissionToken", info.admissionToken());
    values.put("admissionOriginalToken", info.admissionOriginalToken());
    values.put("admissionRevisits", info.admissionRevisits());
    values.put("bypassReason", info.bypassReason());
    values.put("trafficType", info.trafficType());
    values.values().removeIf(Objects::isNull);
    return values;
  }

  private static HttpRequest request(HttpMethod method, String uri) {
    HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, method, uri);
    request.headers().set(HttpHeaderNames.HOST, HOST);
    return request;
  }

  /// The switchable edge headers of `headers` with their values
  private static Map<String, String> edgeValues(HttpHeaders headers) {
    Map<String, String> values = new TreeMap<>();
    EDGE_VALUES.keySet().stream()
        .filter(headers::contains)
        .forEach(name -> values.put(name, headers.get(name)));
    return values;
  }

  /// The ingress handlers that set and read the headers, in the order of [Proxy#addHttpHandlers],
  /// from a client address with [#TRAITS]; the protection is a stand-in that admits the request
  private void startPipeline(UpstreamHeadersConfig config) {
    InetSocketAddress client = new InetSocketAddress(InetAddress.ofLiteral("192.0.2.1"), 4711);
    channel =
        new EmbeddedChannel(
            TestTls.HANDLER,
            new RequestLoggingHandler(metrics, info -> logged.add(logValues(info))),
            new IngressTimeoutHandler(ConnectionConfig.DEFAULT, metrics),
            new IpTraitsHandler(address -> TRAITS),
            new AdmittingProtection(),
            new DownstreamHandler(new RecordingUpstream(), metrics, config.removedHeaders()),
            new ExceptionHandler(metrics)) {
          @Override
          protected SocketAddress remoteAddress0() {
            return client;
          }
        };
  }

  /// Answers the forwarded request with a `200`, which ends the exchange and writes the log
  private void respond() {
    upstreamChannel.writeInbound(
        new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK));
    channel.runPendingTasks();
    Object response = channel.readOutbound();
    assertThat(response).isNotNull();
    ReferenceCountUtil.release(response);
  }

  /// Sets the headers of an admitted crawler as the deflector does
  static final class AdmittingProtection extends ChannelInboundHandlerAdapter {
    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
      if (msg instanceof HttpRequest request) {
        request.headers().set(Deflector.TRAFFIC_TYPE_HEADER, Deflector.TRAFFIC_BOT);
        request.headers().set(Deflector.ADMISSION_TOKEN_HEADER, "Xtoken");
        request.headers().set(Deflector.ADMISSION_ORIGINAL_TOKEN_HEADER, "Xoriginal");
        request.headers().set(Deflector.ADMISSION_REVISITS_HEADER, "7");
        BypassCheck.setBypassReason(request, BypassCheck.REASON_CRAWLER_IP_MATCH);
      }
      ctx.fireChannelRead(msg);
    }
  }

  /// Connects an embedded upstream channel that records the HTTP request it gets and passes the
  /// response it reads to the client, see [FlowAndExceptionTest]
  class RecordingUpstream implements Upstream {

    @Override
    public Future<Channel> connect(ChannelHandlerContext downstreamContext) {
      Promise<Channel> promise = downstreamContext.executor().newPromise();
      upstreamChannel =
          new EmbeddedChannel(
              new ChannelOutboundHandlerAdapter() {
                @Override
                public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise p) {
                  if (msg instanceof HttpRequest request) {
                    forwarded.add(request);
                  }
                  ReferenceCountUtil.release(msg);
                  p.setSuccess();
                }
              },
              new ForwardHandler(downstreamContext.channel(), metrics, "upstream"));
      promise.setSuccess(upstreamChannel);
      return promise;
    }
  }
}
