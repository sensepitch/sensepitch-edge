package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandler;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandler;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http.cookie.ClientCookieDecoder;
import io.netty.handler.codec.http.cookie.Cookie;
import io.netty.handler.codec.http.cookie.DefaultCookie;
import io.netty.handler.codec.http.cookie.ServerCookieEncoder;
import io.prometheus.metrics.model.registry.PrometheusRegistry;
import io.prometheus.metrics.model.snapshots.HistogramSnapshot;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/// @author Jens Wilke
public class DeflectorHandlerTest {

  @RegisterExtension LogCapture logs = new LogCapture();

  private ProtectionHandler handler;
  private final ProxyMetrics metrics = new ProxyMetrics();
  private Channel channel;
  private HttpRequest lastRequest;
  private boolean passed;
  private Object messageWritten;

  /// The clock of the deflector, the challenges of the page are issued with it
  private long now = System.currentTimeMillis();

  static final String TWITTER = "Twitterbot/1.0";
  static final String WHATS_APP = "WhatsApp/3.0.0.0 A";

  @Test
  public void test() throws Exception {
    DeflectorConfig cfg = getDeflectorConfig();
    init(cfg);
    request("/default");
    assertThat(passed).isFalse();
    expectResponseIsChallenge();
    assertThat(trafficType()).isEqualTo("unknown");
    request("/default", WHATS_APP);
    assertThat(passed).isTrue();
    assertThat(trafficType()).isEqualTo("bot");
    request("/bypass");
    assertThat(passed).isTrue();
    assertThat(trafficType()).isEqualTo("unknown");
    request("/bypass/excluded");
    assertThat(passed).isFalse();
    expectResponseIsChallenge();
    request("/default/twitter-bot-does-pass", TWITTER);
    assertThat(passed).isTrue();
  }

  /// @throws Exception
  @Test
  public void testWhatsAppImagePreview() throws Exception {
    DeflectorConfig cfg = getDeflectorConfig();
    init(cfg);
    request("/default", WHATS_APP);
    assertThat(passed).isTrue();
    request("/neverbypass", WHATS_APP);
    assertThat(passed).isFalse();
    expectResponseIsChallenge();
  }

  @Test
  public void testChallengeStepNoCache() throws Exception {
    DeflectorConfig cfg = getDeflectorConfig();
    init(cfg);
    request(Deflector.CHALLENGE_STEP_URL);
    assertThat(passed).isFalse();
    assertThat(messageWritten)
        .isNotNull()
        .isInstanceOfSatisfying(
            HttpResponse.class,
            response -> {
              assertThat(response.status().code()).isEqualTo(204);
              assertThat(response.headers().get("Cache-Control"))
                  .isEqualTo("no-store, no-cache, must-revalidate, max-age=0");
              assertThat(response.headers().get("Pragma")).isEqualTo("no-cache");
              assertThat(response.headers().get("Expires")).isEqualTo("0");
            });
  }

  @Test
  public void testChallengeResourcesNoCache() throws Exception {
    DeflectorConfig cfg = getDeflectorConfig();
    init(cfg);
    request(Deflector.CHALLENGE_RESOURCES_URL + "/style.css");
    assertThat(passed).isFalse();
    expectResponseIsNoCacheOk("text/css; charset=utf-8");
    request(Deflector.CHALLENGE_RESOURCES_URL + "/script.js");
    assertThat(passed).isFalse();
    expectResponseIsNoCacheOk("text/javascript; charset=utf-8");
  }

  @Test
  public void testChallengeSolveAndReceiveAccessCookie() throws Exception {
    DeflectorConfig cfg = getDeflectorConfig();
    init(cfg);
    request("/default");
    assertThat(passed).isFalse();
    assertThat(messageWritten)
        .isNotNull()
        .isInstanceOfSatisfying(
            HttpResponse.class,
            response -> {
              assertThat(response.status().code()).isEqualTo(403);
            });
    HttpResponse challengeResponse = (HttpResponse) messageWritten;
    String challenge = findCookieValue(challengeResponse, Deflector.CHALLENGE_COOKIE_NAME);
    assertThat(challenge).isNotNull();
    String nonce = findNonce(challenge, cfg.hashTargetPrefix(), 0);
    DefaultHttpRequest answer =
        new DefaultHttpRequest(
            HttpVersion.HTTP_1_1,
            HttpMethod.GET,
            Deflector.CHALLENGE_ANSWER_URL + "?challenge=" + challenge + "&nonce=" + nonce);
    request(answer);
    assertThat(passed).isFalse();
    assertThat(messageWritten)
        .isNotNull()
        .isInstanceOfSatisfying(
            HttpResponse.class,
            response -> {
              assertThat(response.status().code()).isEqualTo(200);
            });
    HttpResponse answerResponse = (HttpResponse) messageWritten;
    String token = findCookieValue(answerResponse, Deflector.TOKEN_COOKIE_NAME);
    assertThat(token).isNotNull();
    assertThat(answer.headers().get(Deflector.ADMISSION_TOKEN_HEADER))
        .as("issued token is logged")
        .isEqualTo(token);
    assertThat(trafficType()).isEqualTo("human");
    DefaultHttpRequest req =
        new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/default");
    String cookieHeader =
        ServerCookieEncoder.STRICT.encode(new DefaultCookie(Deflector.TOKEN_COOKIE_NAME, token));
    req.headers().set(HttpHeaderNames.COOKIE, cookieHeader);
    request(req);
    assertThat(passed).isTrue();
    assertThat(trafficType()).isEqualTo("human");
  }

  /// With the `v1` generator first, the page carries a signed challenge, its cookie lives as long
  /// as the challenge. Answering it again, with another nonce, or on another node that shares the
  /// secret, with another address and the `v1` generator not yet first, yields the same token.
  @Test
  public void signedChallengeYieldsTheSameTokenOnReplayAndOnAnotherNode() throws Exception {
    DeflectorConfig cfg = versionOneFirst();
    init(cfg);
    request("/default");
    HttpResponse page = (HttpResponse) messageWritten;
    String challenge = findCookieValue(page, Deflector.CHALLENGE_COOKIE_NAME);
    assertThat(challenge).hasSize(SignedAdmissionTokenGenerator.CHALLENGE_CHARS).startsWith("V");
    Cookie challengeCookie = findCookie(page, Deflector.CHALLENGE_COOKIE_NAME);
    assertThat(challengeCookie.maxAge()).isEqualTo(300);
    assertThat(challengeCookie.isHttpOnly()).as("read by the script").isFalse();
    String nonce = findNonce(challenge, cfg.hashTargetPrefix(), 0);
    String token = answer(challenge, nonce);
    assertThat(token).startsWith("V");
    String otherNonce = findNonce(challenge, cfg.hashTargetPrefix(), Integer.parseInt(nonce) + 1);
    assertThat(answer(challenge, otherNonce)).isEqualTo(token);
    init(
        cfg.toBuilder()
            .serverIpv4Address("192.0.2.1")
            .tokenGenerators(cfg.tokenGenerators().reversed())
            .build());
    assertThat(answer(challenge, nonce)).isEqualTo(token);
  }

  /// The challenge travels in the cookie only: two pages for the same host have the same body and
  /// different challenges.
  @Test
  public void challengePageIsTheSameForEveryVisitorOfAHost() throws Exception {
    init(versionOneFirst());
    request("/default");
    FullHttpResponse first = (FullHttpResponse) messageWritten;
    String firstBody = first.content().toString(StandardCharsets.UTF_8);
    String firstChallenge = findCookieValue(first, Deflector.CHALLENGE_COOKIE_NAME);
    request("/other");
    FullHttpResponse second = (FullHttpResponse) messageWritten;
    assertThat(second.content().toString(StandardCharsets.UTF_8)).isEqualTo(firstBody);
    assertThat(findCookieValue(second, Deflector.CHALLENGE_COOKIE_NAME))
        .isNotEqualTo(firstChallenge);
    assertThat(firstBody).doesNotContain(firstChallenge);
  }

  /// Once the `v1` generator is first, an unsigned challenge is refused even with a correct
  /// proof: the hard cut, the browser solves the new page.
  @Test
  public void unsignedChallengeIsRefusedWhenVersion1Issues() throws Exception {
    DeflectorConfig cfg = versionOneFirst();
    init(cfg);
    String unsigned = TimeBasedChallenge.generateChallengeString(System.currentTimeMillis());
    request(
        Deflector.CHALLENGE_ANSWER_URL
            + "?challenge="
            + unsigned
            + "&nonce="
            + findNonce(unsigned, cfg.hashTargetPrefix(), 0));
    expectStatus(400);
  }

  /// A signed challenge of an unknown generator, and one of `V` with a wrong proof, get 400.
  @Test
  public void signedChallengeOfUnknownGeneratorOrWithWrongProofIsRefused() throws Exception {
    DeflectorConfig cfg = versionOneFirst();
    init(cfg);
    request("/default");
    String challenge =
        findCookieValue((HttpResponse) messageWritten, Deflector.CHALLENGE_COOKIE_NAME);
    String nonce = findNonce(challenge, cfg.hashTargetPrefix(), 0);
    request(
        Deflector.CHALLENGE_ANSWER_URL
            + "?challenge=W"
            + challenge.substring(1)
            + "&nonce="
            + nonce);
    expectStatus(400);
    int wrong = Integer.parseInt(nonce) + 1;
    while (sha256Hex(challenge + wrong).startsWith(cfg.hashTargetPrefix())) {
      wrong++;
    }
    request(Deflector.CHALLENGE_ANSWER_URL + "?challenge=" + challenge + "&nonce=" + wrong);
    expectStatus(400);
  }

  /// The `v1` generator `V` first, the legacy generator `X` second
  private static DeflectorConfig versionOneFirst() {
    DeflectorConfig cfg = getDeflectorConfig();
    return cfg.toBuilder()
        .tokenGenerators(
            List.of(
                AdmissionTokenGeneratorConfig.builder()
                    .secret(SecretConfig.builder().value("asdf").build())
                    .prefix("V")
                    .scheme(SignedAdmissionTokenGenerator.SCHEME)
                    .build(),
                cfg.tokenGenerators().getFirst()))
        .build();
  }

  /// Answers the challenge, expects status 200.
  ///
  /// @return the issued admission token
  private String answer(String challenge, String nonce) throws Exception {
    request(Deflector.CHALLENGE_ANSWER_URL + "?challenge=" + challenge + "&nonce=" + nonce);
    expectStatus(200);
    return findCookieValue((HttpResponse) messageWritten, Deflector.TOKEN_COOKIE_NAME);
  }

  private String trafficType() {
    return lastRequest.headers().get(Deflector.TRAFFIC_TYPE_HEADER);
  }

  /// Each outcome is counted once, challenge resources and progress steps are not counted.
  @Test
  public void countsOutcomes() throws Exception {
    DeflectorConfig cfg = getDeflectorConfig();
    init(cfg);
    request("/default");
    String challenge =
        findCookieValue((HttpResponse) messageWritten, Deflector.CHALLENGE_COOKIE_NAME);
    request(Deflector.CHALLENGE_RESOURCES_URL + "/script.js");
    request(Deflector.CHALLENGE_STEP_URL);
    request(Deflector.CHALLENGE_ANSWER_URL + "?challenge=garbage&nonce=0");
    request(Deflector.CHALLENGE_ANSWER_URL + "?nonce=1");
    String nonce = findNonce(challenge, cfg.hashTargetPrefix(), 0);
    request(Deflector.CHALLENGE_ANSWER_URL + "?challenge=" + challenge + "&nonce=" + nonce);
    String token = findCookieValue((HttpResponse) messageWritten, Deflector.TOKEN_COOKIE_NAME);
    DefaultHttpRequest req =
        new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/default");
    req.headers().set(HttpHeaderNames.COOKIE, Deflector.TOKEN_COOKIE_NAME + "=" + token);
    request(req);
    request("/bypass");
    request("/default", TWITTER);
    PrometheusRegistry registry = new PrometheusRegistry();
    metrics.registerCollectors(registry::register);
    var snapshots = new ScrapedMetrics(registry.scrape());
    Map<String, Double> expected =
        Map.of(
            "challenge_sent", 1.0,
            "answer_rejected", 2.0,
            "answer_accepted", 1.0,
            "passed", 1.0,
            "bypassed", 2.0);
    expected.forEach(
        (outcome, count) ->
            assertThat(
                    snapshots
                        .counter(
                            "sensepitch_deflector_requests",
                            "ingress",
                            "example.com",
                            "outcome",
                            outcome)
                        .getValue())
                .as(outcome)
                .isEqualTo(count));
  }

  /// A request from a known crawler address is counted once with the most relevant list of the
  /// connection; admitted only when the list let it bypass. A list without types counts with the
  /// tag `none`. An admission cookie, a bypass URI, the challenge and its answer count as not
  /// admitted.
  @Test
  public void countsCrawlerRequests() throws Exception {
    DeflectorConfig cfg = getDeflectorConfig();
    init(cfg);
    KnownCrawler untyped = new KnownCrawler("example-untyped", "list", 1, List.of());
    channel.attr(IpTraitsHandler.IP_TRAITS).set(IpTraits.builder().crawler(untyped).build());
    request("/default", "Mozilla/5.0");
    assertThat(passed).isTrue();
    request("/bypass");
    assertThat(passed).isTrue();
    request("/default");
    expectResponseIsChallenge();
    String challenge =
        findCookieValue((HttpResponse) messageWritten, Deflector.CHALLENGE_COOKIE_NAME);
    String nonce = findNonce(challenge, cfg.hashTargetPrefix(), 0);
    request(Deflector.CHALLENGE_ANSWER_URL + "?challenge=" + challenge + "&nonce=" + nonce);
    String token = findCookieValue((HttpResponse) messageWritten, Deflector.TOKEN_COOKIE_NAME);
    DefaultHttpRequest req =
        new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/default");
    req.headers().set(HttpHeaderNames.COOKIE, Deflector.TOKEN_COOKIE_NAME + "=" + token);
    req.headers().set(HttpHeaderNames.USER_AGENT, "Mozilla/5.0");
    request(req);
    assertThat(passed).isTrue();
    assertThat(crawlerCount("true")).isEqualTo(1);
    assertThat(crawlerCount("false")).isEqualTo(4);
    assertThat(metrics.crawlerRequestCounter.collect().getDataPoints()).hasSize(2);
  }

  /// Requests of the untyped list of [#countsCrawlerRequests] by `admitted`
  private double crawlerCount(String admitted) {
    return metrics
        .crawlerRequestCounter
        .labelValues(
            "example.com",
            "example-untyped",
            "1",
            ProxyMetrics.NO_CRAWLER_TAG,
            admitted,
            CrawlerMatch.IP.label)
        .get();
  }

  /// The answer endpoint is reachable by anyone, malformed requests are refused.
  @Test
  public void challengeAnswerWithMissingParameters() throws Exception {
    init(getDeflectorConfig());
    for (String query : List.of("", "?challenge=abc", "?nonce=1", "?challenge=&nonce=")) {
      request(Deflector.CHALLENGE_ANSWER_URL + query);
      expectStatus(400);
    }
  }

  /// The browser sends the challenge cookie of the page with the requests of its stylesheet and
  /// script: they measure the delay from issuing the page, for the request log and the
  /// histogram. Other files, and requests without a valid challenge, measure nothing.
  @Test
  public void stylesheetAndScriptMeasureTheChallengeDelay() throws Exception {
    init(versionOneFirst());
    request("/default");
    String challenge =
        findCookieValue((HttpResponse) messageWritten, Deflector.CHALLENGE_COOKIE_NAME);
    now += 40;
    assertThat(challengeDelay(Deflector.STYLESHEET_FILE, challenge)).isEqualTo("40");
    now += 30;
    assertThat(challengeDelay(Deflector.SCRIPT_FILE, challenge)).isEqualTo("70");
    assertThat(challengeDelay("graya8.png", challenge)).as("not measured").isNull();
    assertThat(challengeDelay(Deflector.SCRIPT_FILE, "W" + challenge.substring(1)))
        .as("unknown generator")
        .isNull();
    assertThat(challengeDelay(Deflector.SCRIPT_FILE, "garbage")).as("not signed").isNull();
    request(Deflector.CHALLENGE_RESOURCES_URL + "/" + Deflector.SCRIPT_FILE);
    assertThat(lastRequest.headers().get(Deflector.CHALLENGE_DELAY_HEADER))
        .as("no cookie")
        .isNull();
    DefaultHttpRequest otherCookie =
        new DefaultHttpRequest(
            HttpVersion.HTTP_1_1,
            HttpMethod.GET,
            Deflector.CHALLENGE_RESOURCES_URL + "/" + Deflector.SCRIPT_FILE);
    otherCookie.headers().set(HttpHeaderNames.COOKIE, "other=1");
    request(otherCookie);
    assertThat(otherCookie.headers().get(Deflector.CHALLENGE_DELAY_HEADER))
        .as("no challenge cookie")
        .isNull();
    expectStatus(200);
    ScrapedMetrics scraped = scrape();
    assertChallengeDelayObserved(scraped, Deflector.STYLESHEET_FILE, 0.040);
    assertChallengeDelayObserved(scraped, Deflector.SCRIPT_FILE, 0.070);
  }

  /// A challenge from a node whose clock is ahead gives a negative delay: it is logged to show
  /// the skew, the histogram does not take it.
  @Test
  public void negativeChallengeDelayIsLoggedOnly() throws Exception {
    init(getDeflectorConfig());
    String ahead = TimeBasedChallenge.generateChallengeString(now + 1000);
    assertThat(challengeDelay(Deflector.SCRIPT_FILE, ahead)).isEqualTo("-1000");
    assertThat(scrape().prometheusText).doesNotContain("sensepitch_challenge_delay_seconds_count");
  }

  /// Requests the file with the challenge cookie, expects status 200.
  ///
  /// @return the challenge delay set on the request for the log, `null` if none
  private String challengeDelay(String file, String challenge) throws Exception {
    DefaultHttpRequest req =
        new DefaultHttpRequest(
            HttpVersion.HTTP_1_1, HttpMethod.GET, Deflector.CHALLENGE_RESOURCES_URL + "/" + file);
    req.headers()
        .set(
            HttpHeaderNames.COOKIE,
            ServerCookieEncoder.STRICT.encode(Deflector.CHALLENGE_COOKIE_NAME, challenge));
    request(req);
    expectStatus(200);
    return req.headers().get(Deflector.CHALLENGE_DELAY_HEADER);
  }

  private ScrapedMetrics scrape() {
    PrometheusRegistry registry = new PrometheusRegistry();
    metrics.registerCollectors(registry::register);
    return new ScrapedMetrics(registry.scrape());
  }

  private static void assertChallengeDelayObserved(
      ScrapedMetrics scraped, String file, double seconds) {
    HistogramSnapshot.HistogramDataPointSnapshot point =
        (HistogramSnapshot.HistogramDataPointSnapshot)
            scraped.datapoint(
                "sensepitch_challenge_delay_seconds", "ingress", "example.com", "file", file);
    assertThat(point.getCount()).as(file).isEqualTo(1);
    assertThat(point.getSum()).as(file).isCloseTo(seconds, within(1e-9));
  }

  @Test
  public void challengeAnswerWithInvalidChallenge() throws Exception {
    init(getDeflectorConfig());
    request(Deflector.CHALLENGE_ANSWER_URL + "?challenge=garbage&nonce=0");
    expectStatus(400);
    assertThat(passed).isFalse();
  }

  @Test
  public void challengeResourceErrors() throws Exception {
    init(getDeflectorConfig());
    request(Deflector.CHALLENGE_RESOURCES_URL + "/");
    expectStatus(400);
    request(Deflector.CHALLENGE_RESOURCES_URL + "/does-not-exist.js");
    expectStatus(404);
  }

  /// Anything but a valid admission token leads to the challenge.
  @Test
  public void invalidAdmissionCookies() throws Exception {
    init(getDeflectorConfig());
    for (String token : List.of("", "Zunknown-prefix", "Xforged")) {
      DefaultHttpRequest req =
          new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/default");
      req.headers().set(HttpHeaderNames.COOKIE, Deflector.TOKEN_COOKIE_NAME + "=" + token);
      request(req);
      assertThat(passed).as("token '" + token + "'").isFalse();
      expectResponseIsChallenge();
    }
  }

  /// URI bypass and crawler detection are both active when both are configured.
  @Test
  public void bypassAndDetectCrawlerCombined() throws Exception {
    init(
        getDeflectorConfig().toBuilder()
            .detectCrawler(DetectCrawlerConfig.builder().build())
            .build());
    request("/bypass");
    assertThat(passed).isTrue();
    request("/default", TWITTER);
    assertThat(passed).isTrue();
    request("/default");
    assertThat(passed).isFalse();
  }

  @Test
  public void serverIpv4AddressMustBeIpv4() {
    assertThatThrownBy(
            () ->
                new Deflector(
                    getDeflectorConfig().toBuilder().serverIpv4Address("::1").build(),
                    new ConfigFiles()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                new Deflector(
                    getDeflectorConfig().toBuilder()
                        .serverIpv4Address("does-not-exist.invalid")
                        .build(),
                    new ConfigFiles()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  /// Every outcome of the lookup, independent of the interfaces of the host that runs the test
  @Test
  public void serverIpv4AddressIsDerivedFromThePublicAddressOrFallsBack() throws Exception {
    Inet4Address publicAddress = (Inet4Address) InetAddress.getByName("203.0.113.7");
    assertThat(Deflector.deriveServerIpv4Address(() -> Optional.of(publicAddress)))
        .isEqualTo(publicAddress.getAddress());
    byte[] fallback = {1, 1, 1, 1};
    assertThat(Deflector.deriveServerIpv4Address(Optional::empty)).isEqualTo(fallback);
    assertThat(
            Deflector.deriveServerIpv4Address(
                () -> {
                  throw new SocketException("no interfaces");
                }))
        .isEqualTo(fallback);
    assertThat(logs.messages(Deflector.class))
        .containsExactly(
            "No public IPv4 address found",
            "Cannot determine public IPv4 server address java.net.SocketException: no interfaces");
  }

  private void expectStatus(int code) {
    assertThat(messageWritten)
        .isInstanceOfSatisfying(
            HttpResponse.class, response -> assertThat(response.status().code()).isEqualTo(code));
  }

  private static DeflectorConfig getDeflectorConfig() {
    DeflectorConfig cfg =
        DeflectorConfig.builder()
            .hashTargetPrefix("8")
            .serverIpv4Address("127.0.0.1")
            .bypass(BypassConfig.builder().uris(List.of("/bypass")).build())
            .noBypass(
                NoBypassConfig.builder().uris(List.of("/neverbypass", "/bypass/excluded")).build())
            .tokenGenerators(
                List.of(
                    AdmissionTokenGeneratorConfig.builder()
                        .secret(SecretConfig.builder().value("asdf").build())
                        .prefix("X")
                        .build()))
            .build();
    return cfg;
  }

  private void expectResponseIsChallenge() {
    assertThat(messageWritten)
        .isNotNull()
        .isInstanceOfSatisfying(
            HttpResponse.class,
            response -> {
              assertThat(response.status().code()).isEqualTo(403);
            });
  }

  private void expectResponseIsNoCacheOk(String expectedContentType) {
    assertThat(messageWritten)
        .isNotNull()
        .isInstanceOfSatisfying(
            HttpResponse.class,
            response -> {
              assertThat(response.status().code()).isEqualTo(200);
              assertThat(response.headers().get("Cache-Control"))
                  .isEqualTo("no-store, no-cache, must-revalidate, max-age=0");
              assertThat(response.headers().get("Pragma")).isEqualTo("no-cache");
              assertThat(response.headers().get("Expires")).isEqualTo("0");
              assertThat(response.headers().get(HttpHeaderNames.CONTENT_TYPE))
                  .isEqualTo(expectedContentType);
              assertThat(response.headers().getInt(HttpHeaderNames.CONTENT_LENGTH))
                  .isGreaterThan(0);
            });
  }

  private String findCookieValue(HttpResponse response, String cookieName) {
    Cookie cookie = findCookie(response, cookieName);
    return cookie == null ? null : cookie.value();
  }

  private Cookie findCookie(HttpResponse response, String cookieName) {
    for (String header : response.headers().getAll(HttpHeaderNames.SET_COOKIE)) {
      Cookie cookie = ClientCookieDecoder.STRICT.decode(header);
      if (cookie.name().equals(cookieName)) {
        return cookie;
      }
    }
    return null;
  }

  /// @param first the first nonce to try
  private String findNonce(String challenge, String targetPrefix, int first) {
    for (long nonce = first; nonce < DeflectorConfig.DEFAULT_POW_MAX_ITERATIONS; nonce++) {
      String hash = sha256Hex(challenge + nonce);
      if (hash.startsWith(targetPrefix)) {
        return Long.toString(nonce);
      }
    }
    throw new IllegalStateException("nonce not found for challenge");
  }

  private String sha256Hex(String value) {
    byte[] hash = Digests.sha256(value.getBytes(StandardCharsets.ISO_8859_1));
    return HexFormat.of().formatHex(hash);
  }

  private void init(DeflectorConfig cfg) {
    ChannelOutboundHandler out =
        new ChannelOutboundHandlerAdapter() {
          @Override
          public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise)
              throws Exception {
            messageWritten = msg;
            super.write(ctx, msg, promise);
          }
        };
    ChannelInboundHandler in =
        new ChannelInboundHandlerAdapter() {
          @Override
          public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
            passed = true;
            super.channelRead(ctx, msg);
          }
        };
    handler =
        new ProtectionHandler(
            new DeflectorHandler(new Deflector(cfg, new ConfigFiles(), () -> now), metrics));
    channel = new EmbeddedChannel(out, handler, in);
  }

  void request(String uri, String userAgent) throws Exception {
    final DefaultHttpRequest req =
        new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, uri);
    req.headers().add("User-Agent", userAgent);
    request(req);
  }

  void request(String uri) throws Exception {
    request(new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, uri));
  }

  void request(HttpRequest req) throws Exception {
    lastRequest = req;
    ChannelHandlerContext ctx = channel.pipeline().context(ProtectionHandler.class);
    messageWritten = null;
    passed = false;
    if (!req.headers().contains(HttpHeaderNames.HOST)) {
      req.headers().set(HttpHeaderNames.HOST, "example.com");
    }
    // as IpTraitsHandler, which runs before the protection
    KnownCrawler crawler = IpTraitsHandler.ipTraits(channel).crawler();
    if (crawler != null) {
      IpTraitsHandler.setCrawlerHeaders(req.headers(), crawler, CrawlerMatch.IP);
    }
    handler.channelRead(ctx, req);
    handler.channelRead(ctx, LastHttpContent.EMPTY_LAST_CONTENT);
  }
}
