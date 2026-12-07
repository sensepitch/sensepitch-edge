package org.sensepitch.edge;

import static io.netty.handler.codec.http.HttpResponseStatus.FORBIDDEN;
import static io.netty.handler.codec.http.HttpResponseStatus.OK;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import net.serenitybdd.junit5.SerenityJUnit5Extension;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/// The admission rules of the crawler IP lists of the Sensepitch Known Crawlers release through
/// the whole ingress pipeline, with the fixture release in
/// `src/test/resources/sensepitch-known-crawlers` (addresses from its `expectations.json`): the
/// most relevant list of the address is sent to the upstream and logged; if it is admitted it
/// bypasses the protection, else it gets the challenge, also when a less relevant list would be
/// admitted; an IP match wins over a User-Agent match, and a User-Agent entry that decides is
/// reported and counted like a list. The matching of the lists is covered by
/// [ReleasedListsKnownCrawlerIpLookupTest], the admission rule and the bypass order by [DetectCrawlerTest].
@ExtendWith(SerenityJUnit5Extension.class)
class KnownCrawlersBDDTest {

  static final String SEARCH = "example-search/crawler";
  static final String SEO = "example-seo/audit";
  static final String AI = "example-ai/user-fetcher";
  static final String IP_MATCH = BypassCheck.REASON_CRAWLER_IP_MATCH;

  /// A browser that pretends to be an admitted crawler with the headers of the edge
  static final Map<String, String> BROWSER =
      Map.of(
          HttpHeaderNames.USER_AGENT.toString(),
          "Mozilla/5.0",
          IpTraitsHandler.CRAWLER_VENDOR_HEADER,
          "forged",
          IpTraitsHandler.CRAWLER_TIER_HEADER,
          "1",
          // removed by StripEdgeHeadersHandler with every other edge header, so an upstream that
          // still reads the former traits header cannot be fooled
          SensepitchHeaders.PREFIX + "Ip-Traits",
          "crawler=forged/bot");

  /// A User-Agent of the built-in list, tier 1
  static final Map<String, String> LISTED_AGENT =
      Map.of(HttpHeaderNames.USER_AGENT.toString(), "Twitterbot/1.0");

  /// The built-in entry of [#LISTED_AGENT]
  static final String TWITTERBOT = "twitter/twitterbot";

  /// A User-Agent of the built-in list, tier 3, not admitted by default
  static final Map<String, String> TIER3_AGENT =
      Map.of(
          HttpHeaderNames.USER_AGENT.toString(),
          "Mozilla/5.0 (Linux; Android 5.0) AppleWebKit/537.36 (KHTML, like Gecko) Mobile"
              + " Safari/537.36 (compatible; Bytespider; spider-feedback@bytedance.com)");

  static final Map<String, String> NO_AGENT = Map.of();

  CompleteTest.Steps steps;

  /// Tier level, excluded types, client address, request headers, expected status, crawler
  /// `vendor/list` and bypass reason, `null` for none
  static Stream<Arguments> scenarios() {
    List<String> none = List.of();
    return Stream.of(
        // an admitted tier 1 address
        Arguments.of(1, none, "192.0.2.1", BROWSER, OK, SEARCH, IP_MATCH),
        // tier 2 is above the default level: reported, not admitted
        Arguments.of(1, none, "198.51.100.1", BROWSER, FORBIDDEN, SEO, null),
        // raising the level admits it
        Arguments.of(2, none, "198.51.100.1", BROWSER, OK, SEO, IP_MATCH),
        // two lists of tier 1, the vendor decides which is the most relevant
        Arguments.of(1, none, "192.0.2.64", BROWSER, OK, AI, IP_MATCH),
        // the most relevant list has an excluded type: challenged, although the other list of
        // the address would be admitted
        Arguments.of(1, List.of("ai-search-crawler"), "192.0.2.64", BROWSER, FORBIDDEN, AI, null),
        // address and User-Agent both match: the address wins
        Arguments.of(1, none, "192.0.2.1", LISTED_AGENT, OK, SEARCH, IP_MATCH),
        // a listed address without a User-Agent is suspicious
        Arguments.of(1, none, "192.0.2.1", NO_AGENT, FORBIDDEN, SEARCH, null),
        // a not admitted address keeps the User-Agent match, the entry is reported instead
        Arguments.of(
            1,
            none,
            "198.51.100.1",
            LISTED_AGENT,
            OK,
            TWITTERBOT,
            BypassCheck.REASON_CRAWLER_AGENT_MATCH),
        // a User-Agent entry above the tier level: challenged, reported
        Arguments.of(1, none, "8.8.8.8", TIER3_AGENT, FORBIDDEN, "bytedance/bytespider", null),
        // the address is reported when neither the address nor the entry is admitted
        Arguments.of(1, none, "198.51.100.1", TIER3_AGENT, FORBIDDEN, SEO, null),
        // no match at all
        Arguments.of(1, none, "8.8.8.8", BROWSER, FORBIDDEN, null, null));
  }

  @ParameterizedTest
  @MethodSource("scenarios")
  void admissionByTheKnownCrawlerIpLookup(
      int admittedTierLevel,
      List<String> excludeTypes,
      String clientIp,
      Map<String, String> headers,
      HttpResponseStatus expectedStatus,
      String expectedCrawler,
      String expectedBypass) {
    steps =
        new CompleteTest.Steps()
            .given_initialized_proxy_with(configWithKnownCrawlers(admittedTierLevel, excludeTypes))
            .given_the_client_address(clientIp)
            .when_requesting_with_headers("withprotection.com", "/", headers)
            .then_the_response_status_is(expectedStatus)
            .then_the_request_crawler_is(expectedCrawler)
            .then_the_request_log_has_crawler_and_bypass(expectedCrawler, expectedBypass);
  }

  /// Bypass block, tier level and excluded types at `deflector.detectCrawler`, client address, URI,
  /// expected status, crawler `vendor/list` and bypass reason, `null` for none
  static Stream<Arguments> scenariosWithBypassBlock() {
    List<String> none = List.of();
    BypassConfig uris = BypassConfig.builder().uris(List.of("/public/*")).build();
    String uriMatch = BypassCheck.REASON_CONFIG_URI_MATCH;
    return Stream.of(
        // an excluded type is honoured, also with a bypass block
        Arguments.of(uris, 1, List.of("ai-search-crawler"), "192.0.2.64", "/", FORBIDDEN, AI, null),
        // tier 2 above the level stays challenged
        Arguments.of(uris, 1, none, "198.51.100.1", "/", FORBIDDEN, SEO, null),
        // raising the level admits it
        Arguments.of(uris, 2, none, "198.51.100.1", "/", OK, SEO, IP_MATCH),
        // the bypass block still lets a configured URI through
        Arguments.of(uris, 1, none, "8.8.8.8", "/public/x", OK, null, uriMatch),
        // an admitted crawler on a bypass URI is reported as the crawler, it is checked first
        Arguments.of(uris, 1, none, "192.0.2.1", "/public/x", OK, SEARCH, IP_MATCH),
        // an excluded crawler on a bypass URI is let through by the URI
        Arguments.of(
            uris, 1, List.of("ai-search-crawler"), "192.0.2.64", "/public/x", OK, AI, uriMatch));
  }

  /// A `bypass` block of the deflector does not bring a crawler detection of its own: the policy
  /// of `deflector.detectCrawler` decides. Before 2026-11-29 the bypass block added one with the
  /// defaults, which admitted every tier 1 list whatever `excludeTypes` said.
  @ParameterizedTest
  @MethodSource("scenariosWithBypassBlock")
  void admissionWithABypassBlock(
      BypassConfig bypass,
      int admittedTierLevel,
      List<String> excludeTypes,
      String clientIp,
      String uri,
      HttpResponseStatus expectedStatus,
      String expectedCrawler,
      String expectedBypass) {
    ProxyConfig config = configWithKnownCrawlers(admittedTierLevel, excludeTypes);
    steps =
        new CompleteTest.Steps()
            .given_initialized_proxy_with(withBypass(config, bypass))
            .given_the_client_address(clientIp)
            .when_requesting_with_headers("withprotection.com", uri, BROWSER)
            .then_the_response_status_is(expectedStatus)
            .then_the_request_crawler_is(expectedCrawler)
            .then_the_request_log_has_crawler_and_bypass(expectedCrawler, expectedBypass);
  }

  /// With the crawler and admission headers switched off, the crawler is still detected and
  /// admitted and the request log keeps crawler and bypass; only the upstream does not get the
  /// headers, see [UpstreamHeadersTest]
  @Test
  void crawlerHeadersSwitchedOff() {
    UpstreamHeaderGroupConfig off = UpstreamHeaderGroupConfig.builder().disabled(true).build();
    ProxyConfig config =
        configWithKnownCrawlers(1, List.of()).toBuilder()
            .upstreamHeaders(UpstreamHeadersConfig.builder().crawler(off).admission(off).build())
            .build();
    steps =
        new CompleteTest.Steps()
            .given_initialized_proxy_with(config)
            .given_the_client_address("192.0.2.1")
            .when_requesting_with_headers("withprotection.com", "/", BROWSER)
            .then_the_response_status_is(OK)
            .then_the_request_log_has_crawler_and_bypass(SEARCH, IP_MATCH);
    List<String> removed = new ArrayList<>(UpstreamHeadersConfig.CRAWLER_HEADERS);
    removed.addAll(UpstreamHeadersConfig.ADMISSION_HEADERS);
    assertThat(steps.ingressChannel.pipeline().get(DownstreamHandler.class).removedHeaders())
        .containsExactlyElementsOf(removed);
  }

  /// The policy may also be set in `bypass.detectCrawler` alone, it is honoured there
  @Test
  void policyInTheBypassBlock() {
    ProxyConfig base = configWithKnownCrawlers(1, List.of());
    DeflectorConfig deflector = base.protection().deflector();
    ProxyConfig config =
        withDeflector(
            base,
            deflector.toBuilder()
                .detectCrawler(null)
                .bypass(
                    BypassConfig.builder()
                        .uris(List.of("/public/*"))
                        .detectCrawler(
                            DetectCrawlerConfig.builder()
                                .excludeTypes(List.of("ai-search-crawler"))
                                .build())
                        .build())
                .build());
    steps =
        new CompleteTest.Steps()
            .given_initialized_proxy_with(config)
            .given_the_client_address("192.0.2.64")
            .when_requesting_with_headers("withprotection.com", "/", BROWSER)
            .then_the_response_status_is(FORBIDDEN)
            .then_the_request_log_has_crawler_and_bypass(AI, null);
    steps.finish_and_check_for_leaks();
    steps =
        new CompleteTest.Steps()
            .given_initialized_proxy_with(config)
            .given_the_client_address("192.0.2.1")
            .when_requesting_with_headers("withprotection.com", "/", BROWSER)
            .then_the_response_status_is(OK)
            .then_the_request_log_has_crawler_and_bypass(SEARCH, IP_MATCH);
  }

  /// Two policies would be ambiguous: setting both is refused at startup and on reload, the
  /// active configuration stays
  @Test
  void policyInBothPlacesIsRefused() {
    ProxyConfig valid = configWithKnownCrawlers(1, List.of());
    ProxyConfig both =
        withBypass(
            valid,
            BypassConfig.builder()
                .detectCrawler(DetectCrawlerConfig.builder().admittedTierLevel(2).build())
                .build());
    String message =
        "protection.deflector.detectCrawler and protection.deflector.bypass.detectCrawler are"
            + " both set, set only one";
    assertThatThrownBy(() -> new Proxy(both, new RequestLogCapture()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(message);
    steps = new CompleteTest.Steps().given_initialized_proxy_with(valid);
    ReloadResult result = steps.proxy.reload(both);
    assertThat(result.applied()).isFalse();
    assertThat(result.message()).isEqualTo("Configuration rejected: " + message);
    steps
        .given_the_client_address("198.51.100.1")
        .when_requesting_with_headers("withprotection.com", "/", BROWSER)
        .then_the_response_status_is(FORBIDDEN);
  }

  /// The counted labels `vendor tier tag admitted` of one scenario of [#crawlerRequestsAreCounted]
  static List<String> searchTags(String admitted) {
    return List.of(
        "example-search 1 search-engine-crawler " + admitted + " ip",
        "example-search 1 mixed-pool " + admitted + " ip",
        "example-search 1 seo-tool " + admitted + " ip");
  }

  /// Tier level, excluded types, client address, request headers and the expected series of
  /// `sensepitch_crawler_requests_total`, `vendor tier tag admitted match`, each counted once
  static Stream<Arguments> crawlerCounts() {
    List<String> none = List.of();
    List<String> ai = List.of("ai-search-crawler");
    return Stream.of(
        // admitted tier 1: one increment per tag of the list
        Arguments.of(1, none, "192.0.2.1", BROWSER, searchTags("true")),
        // the most relevant list has an excluded type
        Arguments.of(
            1,
            ai,
            "192.0.2.64",
            BROWSER,
            List.of(
                "example-ai 1 user-triggered-fetcher false ip",
                "example-ai 1 ai-search-crawler false ip")),
        // tier 2 above the level
        Arguments.of(1, none, "198.51.100.1", BROWSER, List.of("example-seo 2 seo-tool false ip")),
        // no User-Agent: not admitted
        Arguments.of(1, none, "192.0.2.1", NO_AGENT, searchTags("false")),
        // let through by the User-Agent entry, which is counted instead of the list
        Arguments.of(
            1, none, "198.51.100.1", LISTED_AGENT, List.of("twitter 1 preview true ua-exact")),
        // a User-Agent entry without a crawler address
        Arguments.of(1, none, "8.8.8.8", LISTED_AGENT, List.of("twitter 1 preview true ua-exact")),
        // a User-Agent entry above the tier level
        Arguments.of(
            1,
            none,
            "8.8.8.8",
            TIER3_AGENT,
            List.of("bytedance 3 ai-training-crawler false ua-exact")),
        // no crawler address: nothing counted
        Arguments.of(1, none, "8.8.8.8", BROWSER, none));
  }

  /// `sensepitch_crawler_requests_total` counts the deciding crawler once per tag, the most
  /// relevant list of the address or a User-Agent entry, admitted only when it let the request
  /// bypass
  @ParameterizedTest
  @MethodSource("crawlerCounts")
  void crawlerRequestsAreCounted(
      int admittedTierLevel,
      List<String> excludeTypes,
      String clientIp,
      Map<String, String> headers,
      List<String> expected) {
    steps =
        new CompleteTest.Steps()
            .given_initialized_proxy_with(configWithKnownCrawlers(admittedTierLevel, excludeTypes))
            .given_the_client_address(clientIp)
            .when_requesting_with_headers("withprotection.com", "/", headers);
    assertThat(crawlerCounts(steps, 1)).containsExactlyInAnyOrderElementsOf(expected);
  }

  /// With a bypass block the request is counted once, also when a bypass URI lets an excluded
  /// crawler through: not admitted by its list
  @Test
  void crawlerRequestsWithABypassBlockAreCountedOnce() {
    BypassConfig uris = BypassConfig.builder().uris(List.of("/public/*")).build();
    steps =
        new CompleteTest.Steps()
            .given_initialized_proxy_with(withBypass(configWithKnownCrawlers(1, List.of()), uris))
            .given_the_client_address("192.0.2.1")
            .when_requesting_with_headers("withprotection.com", "/", BROWSER)
            .then_the_response_status_is(OK);
    assertThat(crawlerCounts(steps, 1)).containsExactlyInAnyOrderElementsOf(searchTags("true"));
    steps.finish_and_check_for_leaks();
    steps =
        new CompleteTest.Steps()
            .given_initialized_proxy_with(
                withBypass(configWithKnownCrawlers(1, List.of("ai-search-crawler")), uris))
            .given_the_client_address("192.0.2.64")
            .when_requesting_with_headers("withprotection.com", "/public/x", BROWSER)
            .then_the_response_status_is(OK)
            .then_the_request_log_has_crawler_and_bypass(AI, BypassCheck.REASON_CONFIG_URI_MATCH);
    assertThat(crawlerCounts(steps, 1))
        .containsExactlyInAnyOrder(
            "example-ai 1 user-triggered-fetcher false ip",
            "example-ai 1 ai-search-crawler false ip");
  }

  /// Each request on a keep-alive connection counts, the list is looked up once per connection
  @Test
  void crawlerRequestsOnOneConnectionAreCountedEach() {
    steps =
        new CompleteTest.Steps()
            .given_initialized_proxy_with(configWithKnownCrawlers(1, List.of()))
            .given_the_client_address("192.0.2.1")
            .when_requesting_with_headers("withprotection.com", "/", BROWSER);
    var connection = steps.ingressChannel;
    steps.when_requesting_with_headers("withprotection.com", "/2", BROWSER);
    assertThat(steps.ingressChannel).isSameAs(connection);
    assertThat(crawlerCounts(steps, 2)).containsExactlyInAnyOrderElementsOf(searchTags("true"));
  }

  /// The series of `sensepitch_crawler_requests_total` as `vendor tier tag admitted match`; asserts that
  /// each has the ingress `withprotection.com` and the value `count`
  static List<String> crawlerCounts(CompleteTest.Steps steps, int count) {
    return steps.proxy.metrics().crawlerRequestCounter.collect().getDataPoints().stream()
        .map(
            point -> {
              assertThat(point.getLabels().get("ingress")).isEqualTo("withprotection.com");
              assertThat(point.getValue()).isEqualTo(count);
              return String.join(
                  " ",
                  point.getLabels().get("vendor"),
                  point.getLabels().get("tier"),
                  point.getLabels().get("tag"),
                  point.getLabels().get("admitted"),
                  point.getLabels().get("match"));
            })
        .toList();
  }

  static ProxyConfig withBypass(ProxyConfig config, BypassConfig bypass) {
    return withDeflector(
        config, config.protection().deflector().toBuilder().bypass(bypass).build());
  }

  static ProxyConfig withDeflector(ProxyConfig config, DeflectorConfig deflector) {
    return config.toBuilder()
        .protection(config.protection().toBuilder().deflector(deflector).build())
        .build();
  }

  @AfterEach
  void release() {
    if (steps != null) {
      steps.finish_and_check_for_leaks();
    }
  }

  /// [CompleteTest#COMMON_CONFIG] with the fixture release and crawler detection
  static ProxyConfig configWithKnownCrawlers(int admittedTierLevel, List<String> excludeTypes) {
    ProxyConfig common = CompleteTest.COMMON_CONFIG;
    return common.toBuilder()
        .ipLookup(
            IpLookupConfig.builder()
                .knownCrawlers(
                    KnownCrawlersConfig.builder()
                        .directory(
                            ReleasedListsKnownCrawlerIpLookupTest.fixtureDirectory().toString())
                        .build())
                .build())
        .protection(
            common.protection().toBuilder()
                .deflector(
                    common.protection().deflector().toBuilder()
                        .detectCrawler(
                            DetectCrawlerConfig.builder()
                                .admittedTierLevel(admittedTierLevel)
                                .excludeTypes(excludeTypes)
                                .build())
                        .build())
                .build())
        .build();
  }
}
