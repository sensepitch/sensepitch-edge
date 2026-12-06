package org.sensepitch.edge;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.netty.handler.codec.http.cookie.Cookie;
import io.netty.handler.codec.http.cookie.DefaultCookie;
import io.netty.handler.codec.http.cookie.ServerCookieDecoder;
import io.netty.handler.codec.http.cookie.ServerCookieEncoder;
import io.netty.util.CharsetUtil;
import java.net.Inet4Address;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongSupplier;
import org.sensepitch.edge.AdmissionTokenGenerator.VerifiedChallenge;

/// @author Jens Wilke
public class Deflector {

  private static final ProxyLogger LOG = ProxyLogger.get(Deflector.class);

  public static final String CHALLENGE_ANSWER_URL = "/.sensepitch.challenge.complete";
  public static final String CHALLENGE_STEP_URL = "/.sensepitch.challenge.step";
  public static final String CHALLENGE_RESOURCES_URL = "/.sensepitch.challenge.files";

  /// Placeholder in the challenge template for the line naming the host, see
  /// [#connectingToLine].
  static final String CONNECTING_TO_PLACEHOLDER = "{{CONNECTING_TO}}";

  private static final String CONNECTING_TO_HTML = "Connecting to:<br/>%s<br/><br/>";

  public static final String htmlTemplate = ResourceLoader.loadTextFile("challenge/challenge.html");
  public static final String TOKEN_COOKIE_NAME = "sensepitch-tk";
  public static final String CHALLENGE_COOKIE_NAME = "sensepitch-ch";
  private static final long COOKIE_MAX_AGE_SECONDS = 30L * 24 * 60 * 60;

  /// The challenge cookie lives as long as a challenge is accepted, five minutes.
  private static final long CHALLENGE_COOKIE_MAX_AGE_SECONDS = 5 * 60;

  private static final String HISTORY_COOKIE_NAME = "admission0";
  private static final ResourceFiles challengeFiles = new ResourceFiles("challenge/files/");

  /// Request header containing the validated or newly issued admission token
  public static final String ADMISSION_TOKEN_HEADER = SensepitchHeaders.PREFIX + "Admission-Token";

  /// Request header containing the original admission token of the verified `admission0` history
  /// cookie, the one presented or the one issued with the response. Absent without history.
  public static final String ADMISSION_ORIGINAL_TOKEN_HEADER =
      SensepitchHeaders.PREFIX + "Admission-Original-Token";

  /// Request header containing the revisit count of the history, see
  /// [#ADMISSION_ORIGINAL_TOKEN_HEADER]: how many expired admissions the history records.
  public static final String ADMISSION_REVISITS_HEADER =
      SensepitchHeaders.PREFIX + "Admission-Revisits";

  /// Request header containing the challenge delay of a request of a measured challenge resource,
  /// see [#outputChallengeResources]: milliseconds from issuing the challenge in the cookie to
  /// receiving the request. Negative if the challenge was issued by a node whose clock is ahead.
  public static final String CHALLENGE_DELAY_HEADER = SensepitchHeaders.PREFIX + "Challenge-Delay";

  /// The stylesheet of the challenge page, in `<head>`: the browser requests it first, so its
  /// challenge delay comes close to one round trip
  static final String STYLESHEET_FILE = "style.css";

  /// The script of the challenge page, at the end of `<body>`: its challenge delay adds the time
  /// the browser takes to parse the page
  static final String SCRIPT_FILE = "script.js";

  /// The challenge resources whose requests measure the challenge delay, see
  /// [#outputChallengeResources]
  static final Set<String> DELAY_MEASURED_FILES = Set.of(STYLESHEET_FILE, SCRIPT_FILE);

  /// The challenge delay measured by a request of a challenge resource, see
  /// [#outputChallengeResources]
  ///
  /// @param file the requested file, one of [#DELAY_MEASURED_FILES]
  /// @param millis milliseconds from issuing the challenge to receiving the request
  record ChallengeDelay(String file, long millis) {}

  /// Request header telling whether the request is human or bot traffic: [#TRAFFIC_HUMAN],
  /// [#TRAFFIC_BOT] or [#TRAFFIC_UNKNOWN]. Absent if no protection handled the request.
  public static final String TRAFFIC_TYPE_HEADER = SensepitchHeaders.PREFIX + "Traffic-Type";

  /// Traffic type: valid admission cookie or accepted challenge answer
  public static final String TRAFFIC_HUMAN = "human";

  /// Traffic type: detected crawler
  public static final String TRAFFIC_BOT = "bot";

  /// Traffic type: not determined, e.g. a request of the challenge or a configured bypass
  public static final String TRAFFIC_UNKNOWN = "unknown";

  /// The site's difficulty, see [DeflectorConfig#hashTargetPrefix]
  private final String hashTargetPrefix;

  private final NoBypassCheck noBypassCheck;
  private final BypassCheck bypassCheck;

  /// The first generator, it issues the challenges of the challenge page
  private final AdmissionTokenGenerator issuer;

  /// The generators by the prefix of their challenges and tokens, see [#generatorOf]
  private final Map<Character, AdmissionTokenGenerator> generatorsByPrefix = new HashMap<>();

  /// The challenge page of this site without the host line, see [#renderChallengePage]
  private final String challengePage;

  private final long admissionMaxAgeMillis;
  private final long admissionClockSkewMillis;

  private final LongSupplier admissionClock;

  /// @param files reads the secrets of the token generators, see [SecretConfig]
  Deflector(DeflectorConfig cfg, ConfigFiles files) {
    this(cfg, files, System::currentTimeMillis);
  }

  /// Uses a supplied clock for challenges and admission expiry checks.
  Deflector(DeflectorConfig cfg, ConfigFiles files, LongSupplier admissionClock) {
    this.admissionClock = admissionClock;
    hashTargetPrefix = cfg.hashTargetPrefix();
    challengePage = renderChallengePage(cfg.hashTargetPrefix(), cfg.powMaxIterations());
    admissionMaxAgeMillis = cfg.admissionMaxAgeMillis();
    admissionClockSkewMillis = cfg.admissionClockSkewMillis();
    if (cfg.noBypass() != null) {
      noBypassCheck = new DefaultNoBypassCheck(cfg.noBypass());
    } else {
      noBypassCheck = NoBypassCheck.FALSE;
    }
    DetectCrawlerConfig crawlerConfig = detectCrawlerConfig(cfg);
    DetectCrawler detectCrawler = crawlerConfig == null ? null : new DetectCrawler(crawlerConfig);
    if (cfg.bypass() != null) {
      bypassCheck = new DefaultBypassCheck(cfg.bypass(), detectCrawler);
    } else if (detectCrawler != null) {
      bypassCheck = detectCrawler;
    } else {
      bypassCheck = BypassCheck.NO_BYPASS;
    }
    byte[] serverIpv4Address;
    if (cfg.serverIpv4Address() != null) {
      try {
        serverIpv4Address = Inet4Address.getByName(cfg.serverIpv4Address()).getAddress();
      } catch (UnknownHostException e) {
        throw new IllegalArgumentException(e);
      }
      if (serverIpv4Address.length != 4) {
        throw new IllegalArgumentException("IPv4 address expected");
      }
    } else {
      serverIpv4Address = deriveServerIpv4Address(PublicIpv4Finder::findFirstPublicIpv4);
    }
    AdmissionTokenGenerator firstGenerator = null;
    for (AdmissionTokenGeneratorConfig tc : cfg.tokenGenerators()) {
      char prefix = tc.prefix().charAt(0);
      String secret = files.secret(tc.secret());
      AdmissionTokenGenerator generator =
          tc.scheme().equals(SignedAdmissionTokenGenerator.SCHEME)
              ? new SignedAdmissionTokenGenerator(prefix, secret)
              : new DefaultAdmissionTokenGenerator(serverIpv4Address, prefix, secret);
      if (firstGenerator == null) {
        firstGenerator = generator;
      }
      generatorsByPrefix.put(prefix, generator);
    }
    issuer = firstGenerator;
  }

  /// Looks up a public IPv4 address of the host, see [PublicIpv4Finder]
  @FunctionalInterface
  interface PublicIpv4Lookup {
    Optional<Inet4Address> find() throws SocketException;
  }

  /// The server address of the admission tokens when none is configured: the first public IPv4
  /// address of the host, else `1.1.1.1`. The lookup is a parameter, so a test covers every
  /// outcome on any host; the host's own interfaces decide only which one a run takes.
  static byte[] deriveServerIpv4Address(PublicIpv4Lookup lookup) {
    boolean error = false;
    try {
      Optional<Inet4Address> optInet4Address = lookup.find();
      if (optInet4Address.isPresent()) {
        return optInet4Address.get().getAddress();
      }
    } catch (SocketException e) {
      error = true;
      LOG.error("Cannot determine public IPv4 server address " + e);
    }
    if (!error) {
      LOG.error("No public IPv4 address found");
    }
    return new byte[] {1, 1, 1, 1};
  }

  /// The one crawler detection of this deflector: `detectCrawler` if set, else
  /// `bypass.detectCrawler`, else the defaults when there is a `bypass` block, else none. Two
  /// [DetectCrawler]s would let a request through if either admits it, so a stricter policy, e.g.
  /// `excludeTypes`, would have no effect.
  ///
  /// @throws IllegalArgumentException if both `detectCrawler` and `bypass.detectCrawler` are set
  static DetectCrawlerConfig detectCrawlerConfig(DeflectorConfig cfg) {
    BypassConfig bypass = cfg.bypass();
    if (bypass == null) {
      return cfg.detectCrawler();
    }
    if (cfg.detectCrawler() != null && bypass.detectCrawler() != null) {
      throw new IllegalArgumentException(
          "protection.deflector.detectCrawler and protection.deflector.bypass.detectCrawler are"
              + " both set, set only one");
    }
    if (cfg.detectCrawler() != null) {
      return cfg.detectCrawler();
    }
    return bypass.detectCrawler() != null
        ? bypass.detectCrawler()
        : DetectCrawlerConfig.builder().build();
  }

  boolean needsBypass(ChannelHandlerContext ctx, HttpRequest request) {
    return !noBypassCheck.skipBypass(ctx, request)
        && bypassCheck.allowBypass(ctx.channel(), request);
  }

  /// Sends a file of the challenge page. A request of the stylesheet or script, see
  /// [#DELAY_MEASURED_FILES], also measures the challenge delay, see [#challengeDelay].
  ///
  /// @return the challenge delay, `null` if none was measured
  ChallengeDelay outputChallengeResources(ChannelHandlerContext ctx, HttpRequest request) {
    String uri = request.uri();
    int idx = uri.lastIndexOf('/');
    if (idx + 1 >= uri.length()) {
      FullHttpResponse response =
          new DefaultFullHttpResponse(
              HttpVersion.HTTP_1_1, HttpResponseStatus.BAD_REQUEST, Unpooled.EMPTY_BUFFER);
      ctx.writeAndFlush(response);
      return null;
    }
    String fileName = uri.substring(idx + 1);
    ResourceFiles.FileInfo file = challengeFiles.getFile(fileName);
    if (file == null) {
      FullHttpResponse response =
          new DefaultFullHttpResponse(
              HttpVersion.HTTP_1_1, HttpResponseStatus.NOT_FOUND, Unpooled.EMPTY_BUFFER);
      ctx.writeAndFlush(response);
      return null;
    }
    ChallengeDelay delay =
        DELAY_MEASURED_FILES.contains(fileName) ? challengeDelay(request, fileName) : null;
    FullHttpResponse response =
        new DefaultFullHttpResponse(
            HttpVersion.HTTP_1_1, HttpResponseStatus.OK, file.buf().retainedDuplicate());
    response
        .headers()
        .set(HttpHeaderNames.CACHE_CONTROL, "no-store, no-cache, must-revalidate, max-age=0");
    response.headers().set(HttpHeaderNames.PRAGMA, "no-cache");
    response.headers().set(HttpHeaderNames.EXPIRES, "0");
    response.headers().set(HttpHeaderNames.CONTENT_TYPE, file.mimeType());
    response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, file.buf().readableBytes());
    ctx.writeAndFlush(response);
    return delay;
  }

  /// Measures the round trip of a new client: the browser sends the challenge cookie of the page
  /// with the requests of its resources, and the challenge carries its issue time. The challenge
  /// is verified by its generator, so the time is within the range a challenge is accepted in,
  /// and authentic for the `v1` scheme; a client can make up a `legacy` one, see
  /// [TimeBasedChallenge]. A cookie with a challenge from another node, or from a challenge page
  /// in another tab, gives the delay of that page. The delay is set as
  /// [#CHALLENGE_DELAY_HEADER] on the request, so the request log has it.
  ///
  /// @return the delay from issuing the challenge to now, `null` without a valid challenge cookie
  private ChallengeDelay challengeDelay(HttpRequest request, String file) {
    String cookieHeader = request.headers().get(HttpHeaderNames.COOKIE);
    if (cookieHeader == null) {
      return null;
    }
    String challenge = null;
    for (Cookie c : ServerCookieDecoder.LAX.decode(cookieHeader)) {
      if (c.name().equals(CHALLENGE_COOKIE_NAME)) {
        challenge = c.value();
      }
    }
    if (challenge == null) {
      return null;
    }
    long nowMillis = admissionClock.getAsLong();
    AdmissionTokenGenerator generator = challengeGeneratorOf(challenge);
    VerifiedChallenge verified =
        generator == null ? null : generator.verifyChallenge(challenge, nowMillis);
    if (verified == null) {
      return null;
    }
    long delayMillis = nowMillis - verified.issuedMillis();
    request.headers().set(CHALLENGE_DELAY_HEADER, Long.toString(delayMillis));
    return new ChallengeDelay(file, delayMillis);
  }

  /// The challenge page of a site, rendered once: everything but the host line. The challenge
  /// itself travels in the [#CHALLENGE_COOKIE_NAME] cookie, so the page is the same for every
  /// visitor of a host.
  private static String renderChallengePage(String targetPrefix, int maxIterations) {
    return htmlTemplate
        .replace("files/", CHALLENGE_RESOURCES_URL + "/")
        .replace("{{ENDPOINT}}", CHALLENGE_ANSWER_URL)
        .replace("{{STEP}}", CHALLENGE_STEP_URL)
        .replace("{{PREFIX}}", targetPrefix)
        .replace("{{MAX_ITERATIONS}}", Integer.toString(maxIterations))
        .replace("{{TOKEN_COOKIE}}", TOKEN_COOKIE_NAME)
        .replace("{{CHALLENGE_COOKIE}}", CHALLENGE_COOKIE_NAME);
  }

  /// Sends the challenge page with a new challenge of the issuer in the [#CHALLENGE_COOKIE_NAME]
  /// cookie, readable by the script.
  void outputChallengeHtml(
      ChannelHandlerContext ctx, HttpRequest request, AdmissionCheck admission) {
    String challenge = issuer.newChallenge(admissionClock.getAsLong());
    // the only part that differs per request; the host is substituted after the placeholders, so
    // nothing of it is taken for a placeholder or resource path
    String msg = challengePage.replace(CONNECTING_TO_PLACEHOLDER, connectingToLine(request));
    // from the channel allocator, so the plaintext is already in direct memory for BoringSSL,
    // see the comment in ResourceFiles. buffer() rather than directBuffer() to keep honouring
    // -Dio.netty.noPreferDirect.
    ByteBuf buf = ctx.alloc().buffer(msg.length());
    buf.writeCharSequence(msg, CharsetUtil.UTF_8);
    FullHttpResponse response =
        new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.FORBIDDEN, buf);
    response
        .headers()
        .set(HttpHeaderNames.CACHE_CONTROL, "no-store, no-cache, must-revalidate, max-age=0");
    response.headers().set(HttpHeaderNames.PRAGMA, "no-cache");
    response.headers().set(HttpHeaderNames.EXPIRES, "0");
    response.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/html; charset=UTF-8");
    response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, buf.readableBytes());
    addCookie(response, CHALLENGE_COOKIE_NAME, challenge, false, CHALLENGE_COOKIE_MAX_AGE_SECONDS);
    if (admission.expiredToken() != null) {
      addHistoryCookie(response, request, admission);
      // A challenge page reload must not count the same expired admission again.
      addCookie(response, TOKEN_COOKIE_NAME, "", false, 0);
    }
    ctx.writeAndFlush(response);
  }

  /// Names the requested host on the challenge page, so the visitor sees which site checks the
  /// browser. The `Host` header is sanitized already, see [SanitizeHostHandler], it is escaped
  /// anyway, since a pipeline without that handler would pass on what the client sent.
  ///
  /// @return the HTML line with the host, or empty if the request has no usable host, e.g. one of
  ///   [SanitizeHostHandler#SPECIAL_HOSTS]
  private static String connectingToLine(HttpRequest request) {
    String host = request.headers().get(HttpHeaderNames.HOST);
    if (host == null || host.isBlank() || SanitizeHostHandler.SPECIAL_HOSTS.contains(host)) {
      return "";
    }
    return CONNECTING_TO_HTML.formatted(escapeHtml(host));
  }

  /// Escapes text for HTML element content and quoted attribute values; neither the JDK nor
  /// Netty offer this.
  private static String escapeHtml(String text) {
    StringBuilder sb = new StringBuilder(text.length());
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      switch (c) {
        case '&' -> sb.append("&amp;");
        case '<' -> sb.append("&lt;");
        case '>' -> sb.append("&gt;");
        case '"' -> sb.append("&quot;");
        case '\'' -> sb.append("&#39;");
        default -> sb.append(c);
      }
    }
    return sb.toString();
  }

  /// Advances the verified history of the request or starts it with the admission that just
  /// expired, and sets the history headers of the request to the issued values for the log.
  private void addHistoryCookie(
      FullHttpResponse response, HttpRequest request, AdmissionCheck admission) {
    History history = admission.history();
    History next =
        history == null
            ? new History(admission.expiredToken(), 1)
            : new History(history.originalToken(), history.revisits() + 1);
    setHistoryHeaders(request, next);
    String payload = next.originalToken() + "." + next.revisits();
    String value = payload + "." + generatorOf(next.originalToken()).signHistory(payload);
    addCookie(response, HISTORY_COOKIE_NAME, value, true, COOKIE_MAX_AGE_SECONDS);
  }

  /// Passes the history to the request log, like [#ADMISSION_TOKEN_HEADER].
  private static void setHistoryHeaders(HttpRequest request, History history) {
    request.headers().set(ADMISSION_ORIGINAL_TOKEN_HEADER, history.originalToken());
    request.headers().set(ADMISSION_REVISITS_HEADER, Long.toString(history.revisits()));
  }

  /// Appends a host-only cookie so the challenge and history can travel in the same response.
  private static void addCookie(
      FullHttpResponse response, String name, String value, boolean httpOnly, long maxAge) {
    Cookie cookie = new DefaultCookie(name, value);
    cookie.setHttpOnly(httpOnly);
    cookie.setSecure(true);
    cookie.setPath("/");
    cookie.setMaxAge(maxAge);
    response.headers().add(HttpHeaderNames.SET_COOKIE, ServerCookieEncoder.STRICT.encode(cookie));
  }

  /// A correct answer: the challenge as the generator that issued it verified it
  record CorrectAnswer(AdmissionTokenGenerator generator, VerifiedChallenge challenge) {}

  /// Checks the challenge answer in the request, without responding, see
  /// [#respondToChallengeAnswer]. The challenge is verified by the generator it names, see
  /// [#challengeGeneratorOf], and the proof against this site's target.
  ///
  /// @return the correct answer, `null` if it is not correct
  CorrectAnswer verifyChallengeAnswer(HttpRequest req) {
    QueryStringDecoder decoder = new QueryStringDecoder(req.uri());
    Map<String, List<String>> params = decoder.parameters();
    String challenge = firstParameter(params, "challenge");
    String nonce = firstParameter(params, "nonce");
    if (challenge == null || nonce == null) {
      return null;
    }
    AdmissionTokenGenerator generator = challengeGeneratorOf(challenge);
    VerifiedChallenge verified =
        generator == null ? null : generator.verifyChallenge(challenge, admissionClock.getAsLong());
    if (verified == null || !proofMatches(hashTargetPrefix, challenge, nonce)) {
      return null;
    }
    return new CorrectAnswer(generator, verified);
  }

  /// The proof of work of an answer: the browser searched for a nonce so that the digest starts
  /// with the site's target. ISO-8859-1 gives the bytes of the script's `charCodeAt` hashing.
  ///
  /// @return `true` if the lowercase hex SHA-256 of the ISO-8859-1 bytes of challenge and nonce
  ///   starts with the target
  static boolean proofMatches(String targetPrefix, String challenge, String nonce) {
    byte[] hash = Digests.sha256((challenge + nonce).getBytes(StandardCharsets.ISO_8859_1));
    return HexFormat.of().formatHex(hash).startsWith(targetPrefix);
  }

  /// A signed challenge names its generator by its first character, any other challenge is
  /// verified by the issuer. So an unsigned challenge is accepted only while the issuer is of the
  /// `legacy` scheme, and a signed one by every node that has its generator, in any position.
  ///
  /// @return the generator, `null` if the challenge names an unknown one
  private AdmissionTokenGenerator challengeGeneratorOf(String challenge) {
    return challenge.length() == SignedAdmissionTokenGenerator.CHALLENGE_CHARS
        ? generatorsByPrefix.get(challenge.charAt(0))
        : issuer;
  }

  /// Responds to a challenge answer: issues the admission cookie if it was correct, see
  /// [#verifyChallengeAnswer], with the generator of the challenge. The issued token is also set
  /// as [#ADMISSION_TOKEN_HEADER] on the request, so the request log has it. An answer with an
  /// expired admission advances the history, see [#checkAdmissionCookie(HttpRequest, long)].
  ///
  /// @param answer the correct answer, `null` for status 400
  void respondToChallengeAnswer(
      ChannelHandlerContext ctx,
      HttpRequest request,
      CorrectAnswer answer,
      AdmissionCheck admission) {
    FullHttpResponse response;
    if (answer != null) {
      response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
      String cookieValue = answer.generator().newAdmission(answer.challenge());
      request.headers().set(ADMISSION_TOKEN_HEADER, cookieValue);
      if (admission.expiredToken() != null) {
        addHistoryCookie(response, request, admission);
      }
      addCookie(response, TOKEN_COOKIE_NAME, cookieValue, false, COOKIE_MAX_AGE_SECONDS);
    } else {
      response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.BAD_REQUEST);
    }
    ctx.writeAndFlush(response);
  }

  /// @return the first value of the parameter, `null` if absent or empty
  private static String firstParameter(Map<String, List<String>> params, String name) {
    List<String> values = params.get(name);
    if (values == null || values.isEmpty() || values.getFirst().isEmpty()) {
      return null;
    }
    return values.getFirst();
  }

  /// Result of [#checkAdmissionCookie(HttpRequest)]
  ///
  /// @param expiredToken the authentic admission token that is too old, or `null`
  /// @param history the verified `admission0` history the request carries, or `null`
  record AdmissionCheck(boolean accepted, String expiredToken, History history) {
    static final AdmissionCheck ACCEPTED = new AdmissionCheck(true, null, null);
    static final AdmissionCheck REJECTED = new AdmissionCheck(false, null, null);
  }

  /// Content of a verified `admission0` cookie
  ///
  /// @param originalToken the admission whose expiry started the history
  /// @param revisits how many expired admissions the history records, starting at 1
  record History(String originalToken, long revisits) {}

  AdmissionCheck checkAdmissionCookie(HttpRequest request) {
    return checkAdmissionCookie(request, admissionClock.getAsLong());
  }

  /// Checks the admission cookie in the request against the current wall clock `nowMillis`, so
  /// the age limits are testable without real time, see [#checkAdmissionToken]. Verifies the
  /// `admission0` history cookie only when the request carries one, so other requests pay no HMAC.
  /// A verified history is set as [#ADMISSION_ORIGINAL_TOKEN_HEADER] and
  /// [#ADMISSION_REVISITS_HEADER] on the request, so the request log has it.
  AdmissionCheck checkAdmissionCookie(HttpRequest request, long nowMillis) {
    String cookieHeader = request.headers().get(HttpHeaderNames.COOKIE);
    if (cookieHeader == null) {
      return AdmissionCheck.REJECTED;
    }
    String admissionToken = null;
    History history = null;
    for (Cookie c : ServerCookieDecoder.LAX.decode(cookieHeader)) {
      if (c.name().equals(TOKEN_COOKIE_NAME)) {
        admissionToken = c.value();
      } else if (c.name().equals(HISTORY_COOKIE_NAME)) {
        history = verifyHistory(c.value());
      }
    }
    AdmissionCheck check = checkAdmissionToken(request, admissionToken, nowMillis);
    if (history == null) {
      return check;
    }
    setHistoryHeaders(request, history);
    return new AdmissionCheck(check.accepted(), check.expiredToken(), history);
  }

  /// Checks the token of the admission cookie. A token is accepted only when its checksum is
  /// valid, it is not older than the configured maximum age and its creation time is not further
  /// in the future than the configured clock skew allowance.
  ///
  /// @param admissionToken the cookie value, `null` if there is no admission cookie
  private AdmissionCheck checkAdmissionToken(
      HttpRequest request, String admissionToken, long nowMillis) {
    if (admissionToken == null || admissionToken.isEmpty()) {
      return AdmissionCheck.REJECTED;
    }
    AdmissionTokenGenerator generator = generatorOf(admissionToken);
    if (generator == null) {
      return AdmissionCheck.REJECTED;
    }
    long creationMillis = generator.checkAdmission(admissionToken);
    if (creationMillis == 0 || admissionTooFarFuture(creationMillis, nowMillis)) {
      return AdmissionCheck.REJECTED;
    }
    if (admissionExpired(creationMillis, nowMillis)) {
      return new AdmissionCheck(false, admissionToken, null);
    }
    request.headers().set(ADMISSION_TOKEN_HEADER, admissionToken);
    return AdmissionCheck.ACCEPTED;
  }

  /// The generator that issued a token, by its first character; the generator checks the rest.
  ///
  /// @return the generator, `null` if the token is empty or names an unknown prefix
  private AdmissionTokenGenerator generatorOf(String token) {
    return token.isEmpty() ? null : generatorsByPrefix.get(token.charAt(0));
  }

  /// Parses an `admission0` cookie value, `original-token.count.tag`, and checks its signature
  /// with the secret of the token generator the original token names. Tokens differ in length
  /// per scheme, so the count and the tag are taken from the right.
  ///
  /// @return the history, `null` if malformed, forged or signed with a retired key
  private History verifyHistory(String value) {
    int signatureStart = value.lastIndexOf('.');
    int countStart = value.lastIndexOf('.', signatureStart - 1);
    if (countStart < 0) {
      return null;
    }
    String token = value.substring(0, countStart);
    AdmissionTokenGenerator signer = generatorOf(token);
    String payload = value.substring(0, signatureStart);
    if (signer == null || !signer.verifyHistory(payload, value.substring(signatureStart + 1))) {
      return null;
    }
    return new History(token, Long.parseLong(payload.substring(countStart + 1)));
  }

  /// @return `true` if the token is older than the configured maximum admission age
  private boolean admissionExpired(long creationMillis, long nowMillis) {
    return nowMillis - creationMillis > admissionMaxAgeMillis;
  }

  /// @return `true` if the token creation time lies further in the future than the configured
  ///   clock skew allowance, which happens when issuing and verifying servers disagree on the
  ///   wall clock
  private boolean admissionTooFarFuture(long creationMillis, long nowMillis) {
    return creationMillis - nowMillis > admissionClockSkewMillis;
  }
}
