package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpVersion;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/// @author Jens Wilke
public class DetectCrawlerTest {

  @Test
  public void builtinList() {
    DetectCrawler detectCrawler = new DetectCrawler(DetectCrawlerConfig.builder().build());
    assertThat(checkBypass(detectCrawler, "Any")).isFalse();
    assertThat(checkBypass(detectCrawler, null)).isFalse();
    assertThat(checkBypass(detectCrawler, "Twitterbot/1.0")).isTrue();
    // in the release, so only admitted by its address
    assertThat(checkBypass(detectCrawler, GOOGLEBOT_AGENT)).isFalse();
  }

  static final String GOOGLEBOT_AGENT =
      "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)";

  /// A list of the most trustworthy tier, admitted by default
  static final KnownCrawler AMAZONBOT =
      new KnownCrawler("amazon", "amazonbot", 1, List.of("search-engine-crawler"));

  static final String AMAZONBOT_AGENT =
      "Mozilla/5.0 AppleWebKit/537.36 (KHTML, like Gecko; compatible; Amazonbot/0.1;"
          + " +https://developer.amazon.com/support/amazonbot) Chrome/119.0.6045.214"
          + " Safari/537.36";

  /// Only the traits the connection holds count: the user agent alone is not sufficient,
  /// Amazonbot is detected by its IP, and a client sending the crawler headers itself gets no
  /// bypass
  @Test
  public void testCrawlerIpMatch() {
    DetectCrawler detectCrawler = new DetectCrawler(DetectCrawlerConfig.builder().build());
    assertThat(checkBypass(detectCrawler, AMAZONBOT_AGENT)).isFalse();
    HttpRequest request = request(AMAZONBOT_AGENT);
    var channel = new EmbeddedChannel();
    request.headers().set(IpTraitsHandler.CRAWLER_VENDOR_HEADER, AMAZONBOT.vendor());
    request.headers().set(IpTraitsHandler.CRAWLER_TIER_HEADER, AMAZONBOT.tier());
    assertThat(detectCrawler.allowBypass(channel, request)).isFalse();
    channel.attr(IpTraitsHandler.IP_TRAITS).set(IpTraits.builder().crawler(AMAZONBOT).build());
    assertThat(detectCrawler.allowBypass(channel, request)).isTrue();
    channel.finishAndReleaseAll();
    assertThat(request.headers().get(Deflector.TRAFFIC_TYPE_HEADER))
        .isEqualTo(Deflector.TRAFFIC_BOT);
    assertThat(request.headers().get(BypassCheck.HEADER)).isEqualTo("crawler-ip-match");
  }

  /// The address is the stronger evidence: with a listed User-Agent and a crawler address the
  /// reason is the IP match
  @Test
  public void ipMatchWinsOverAgentMatch() {
    DetectCrawler detectCrawler = new DetectCrawler(DetectCrawlerConfig.builder().build());
    HttpRequest request = request("Twitterbot/1.0");
    var channel = new EmbeddedChannel();
    channel.attr(IpTraitsHandler.IP_TRAITS).set(IpTraits.builder().crawler(AMAZONBOT).build());
    assertThat(detectCrawler.allowBypass(channel, request)).isTrue();
    channel.finishAndReleaseAll();
    assertThat(request.headers().get(BypassCheck.HEADER)).isEqualTo("crawler-ip-match");
  }

  /// The admission rule: a tier up to `admittedTierLevel` and none of the `excludeTypes`
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "1 | ''                  | 1 | search-engine-crawler | true",
        "1 | ''                  | 2 | search-engine-crawler | false",
        "2 | ''                  | 2 | search-engine-crawler | true",
        "1 | ai-training-crawler | 1 | search-engine-crawler | true",
        "1 | ai-training-crawler | 1 | ai-training-crawler   | false",
      })
  public void admission(
      int admittedTierLevel, String excludeType, int tier, String type, boolean admitted) {
    DetectCrawler detectCrawler =
        new DetectCrawler(
            DetectCrawlerConfig.builder()
                .disableBuiltinDatabase(true)
                .admittedTierLevel(admittedTierLevel)
                .excludeTypes(excludeType.isEmpty() ? List.of() : List.of(excludeType))
                .build());
    var crawler = new KnownCrawler("example", "bot", tier, List.of("cdn", type));
    var channel = new EmbeddedChannel();
    channel.attr(IpTraitsHandler.IP_TRAITS).set(IpTraits.builder().crawler(crawler).build());
    assertThat(detectCrawler.allowBypass(channel, request(AMAZONBOT_AGENT))).isEqualTo(admitted);
    channel.finishAndReleaseAll();
  }

  private static HttpRequest request(String userAgent) {
    HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/");
    request.headers().set(HttpHeaderNames.USER_AGENT, userAgent);
    return request;
  }

  private static boolean checkBypass(DetectCrawler detectCrawler, String userAgent) {
    HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/");
    if (userAgent != null) {
      request.headers().set(HttpHeaderNames.USER_AGENT, userAgent);
    }
    var channel = new EmbeddedChannel();
    boolean f = detectCrawler.allowBypass(channel, request);
    channel.finishAndReleaseAll();
    return f;
  }

  /// Writes the entry `<operator>/<bot>.yaml` of an own crawler list
  static void writeEntry(Path list, String operator, String bot, String yaml) throws IOException {
    Path directory = Files.createDirectories(list.resolve(operator));
    Files.writeString(directory.resolve(bot + DetectCrawler.FILE_SUFFIX), yaml);
  }

  /// An entry of an own crawler list, admitted by default
  static final String MY_BOT = "tier: 1\nagent: \"MyBot/1.0\"\n";

  private static DetectCrawler ownList(Path list) {
    return ownList(list, DetectCrawlerConfig.builder());
  }

  private static DetectCrawler ownList(Path list, DetectCrawlerConfig.Builder config) {
    return new DetectCrawler(
        config.disableBuiltinDatabase(true).crawlerDirectory(list.toString()).build());
  }

  /// Runs the check for `agent` from a client whose address has the known crawler `address`
  ///
  /// @param address `null` for an address without one
  private static HttpRequest check(
      DetectCrawler detectCrawler, String agent, KnownCrawler address, boolean bypassed) {
    return checkFrom(detectCrawler, agent, IpTraits.builder().crawler(address).build(), bypassed);
  }

  /// Runs the check for `agent` from a client whose address has the `traits`
  private static HttpRequest checkFrom(
      DetectCrawler detectCrawler, String agent, IpTraits traits, boolean bypassed) {
    HttpRequest request = request(agent);
    var channel = new EmbeddedChannel();
    channel.attr(IpTraitsHandler.IP_TRAITS).set(traits);
    assertThat(detectCrawler.allowBypass(channel, request)).as(agent).isEqualTo(bypassed);
    channel.finishAndReleaseAll();
    return request;
  }

  /// Asserts the crawler headers of a request, `name` and `match` `null` for none
  private static void assertCrawler(HttpRequest request, String name, CrawlerMatch match) {
    var headers = request.headers();
    String vendor = headers.get(IpTraitsHandler.CRAWLER_VENDOR_HEADER);
    assertThat(
            vendor == null ? null : vendor + "/" + headers.get(IpTraitsHandler.CRAWLER_LIST_HEADER))
        .isEqualTo(name);
    assertThat(headers.get(IpTraitsHandler.CRAWLER_MATCH_HEADER))
        .isEqualTo(match == null ? null : match.label);
  }

  /// Each way to match, with its reason and the entry reported in the crawler headers; an own
  /// list replaces the built-in one
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "'{tier: 1, agent: MyBot/1.0}'                    | MyBot/1.0                | UA_EXACT",
        "'{tier: 1, prefix: MyBot/}'                      | MyBot/2.0                | UA_PREFIX",
        "'{tier: 1, fragment: +https://example.com/bot}'  | X +https://example.com/bot | UA_FRAGMENT",
        "'{tier: 1, regexp: \"Bot/\\\\d+ \\\\(mine\\\\)\"}' | MyBot/3 (mine)           | UA_REGEXP",
      })
  public void eachWayToMatch(String yaml, String agent, CrawlerMatch match, @TempDir Path list)
      throws Exception {
    writeEntry(list, "me", "mybot", yaml);
    DetectCrawler detectCrawler = ownList(list);
    HttpRequest request = check(detectCrawler, agent, null, true);
    assertCrawler(request, "me/mybot", match);
    assertThat(request.headers().get(BypassCheck.HEADER)).isEqualTo(match.bypassReason);
    assertThat(request.headers().get(IpTraitsHandler.CRAWLER_TIER_HEADER)).isEqualTo("1");
    assertThat(request.headers().get(Deflector.TRAFFIC_TYPE_HEADER))
        .isEqualTo(Deflector.TRAFFIC_BOT);
    check(detectCrawler, "Twitterbot/1.0", null, false);
    check(detectCrawler, "Other http", null, false);
  }

  /// Exact before prefix before fragment before regexp; among prefixes the longest, among
  /// fragments and regexps the most relevant entry. The first match decides, also if it is not
  /// admitted.
  @Test
  public void orderOfTheWaysToMatch(@TempDir Path list) throws Exception {
    String agent = "MyBot/1.0 (+http://example.com/bot)";
    writeEntry(list, "a", "exact", "{tier: 1, agent: \"" + agent + "\"}");
    writeEntry(list, "b", "prefix", "{tier: 1, prefix: MyBot/}");
    writeEntry(list, "b", "longer-prefix", "{tier: 3, prefix: MyBot/1}");
    writeEntry(list, "c", "fragment", "{tier: 2, fragment: \"http://example.com\"}");
    writeEntry(list, "c", "other-fragment", "{tier: 1, fragment: \"+http://example.com/bot\"}");
    writeEntry(list, "d", "regexp", "{tier: 1, regexp: MyBot}");
    DetectCrawler detectCrawler = ownList(list);
    assertCrawler(check(detectCrawler, agent, null, true), "a/exact", CrawlerMatch.UA_EXACT);
    assertCrawler(
        check(detectCrawler, "MyBot/1.1 (+http://example.com/bot)", null, false),
        "b/longer-prefix",
        CrawlerMatch.UA_PREFIX);
    assertCrawler(
        check(detectCrawler, "MyBot/2.0", null, true), "b/prefix", CrawlerMatch.UA_PREFIX);
    assertCrawler(
        check(detectCrawler, "Your MyBot +http://example.com/bot", null, true),
        "c/other-fragment",
        CrawlerMatch.UA_FRAGMENT);
    assertCrawler(
        check(detectCrawler, "Your MyBot", null, true), "d/regexp", CrawlerMatch.UA_REGEXP);
  }

  /// An entry is admitted by the rule of the address lists: tier and excluded types
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "1 | ''         | 1 | seo-tool | true",
        "1 | ''         | 2 | seo-tool | false",
        "2 | ''         | 2 | seo-tool | true",
        "1 | seo-tool   | 1 | seo-tool | false",
        "1 | ads-crawler | 1 | seo-tool | true",
      })
  public void admissionOfAnEntry(
      int admittedTierLevel,
      String excludeType,
      int tier,
      String type,
      boolean admitted,
      @TempDir Path list)
      throws Exception {
    writeEntry(list, "me", "mybot", "{tier: " + tier + ", types: [" + type + "], agent: MyBot}");
    DetectCrawler detectCrawler =
        ownList(
            list,
            DetectCrawlerConfig.builder()
                .admittedTierLevel(admittedTierLevel)
                .excludeTypes(excludeType.isEmpty() ? List.of() : List.of(excludeType)));
    HttpRequest request = check(detectCrawler, "MyBot", null, admitted);
    assertCrawler(request, "me/mybot", CrawlerMatch.UA_EXACT);
    assertThat(request.headers().get(IpTraitsHandler.CRAWLER_TYPES_HEADER)).isEqualTo(type);
  }

  /// One crawler is reported: an admitted address before an entry; an admitted entry instead of
  /// an address that is not admitted; with nothing admitted the address, as [IpTraitsHandler]
  /// set it, here none
  @Test
  public void theDecidingCrawlerIsReported(@TempDir Path list) throws Exception {
    writeEntry(list, "me", "mybot", MY_BOT);
    writeEntry(list, "me", "lowbot", "{tier: 3, types: [seo-tool], agent: LowBot}");
    DetectCrawler detectCrawler = ownList(list);
    KnownCrawler tier2 = new KnownCrawler("example", "bot", 2, List.of());
    HttpRequest admittedAddress = check(detectCrawler, "MyBot/1.0", AMAZONBOT, true);
    assertCrawler(admittedAddress, null, null);
    assertThat(admittedAddress.headers().get(BypassCheck.HEADER))
        .isEqualTo(BypassCheck.REASON_CRAWLER_IP_MATCH);
    assertCrawler(
        check(detectCrawler, "MyBot/1.0", tier2, true), "me/mybot", CrawlerMatch.UA_EXACT);
    assertCrawler(check(detectCrawler, "LowBot", tier2, false), null, null);
    HttpRequest entryOnly = check(detectCrawler, "LowBot", null, false);
    assertCrawler(entryOnly, "me/lowbot", CrawlerMatch.UA_EXACT);
    assertThat(entryOnly.headers().get(BypassCheck.HEADER)).isNull();
  }

  /// The built-in entries have a tier: a tier 3 entry gets the challenge with the defaults; the
  /// regexp of the WhatsApp iOS share extension needs the ten digit build, the one of the Yandex
  /// mobile robot the bot at the end
  @Test
  public void builtinEntriesHaveATier() {
    DetectCrawler detectCrawler = new DetectCrawler(DetectCrawlerConfig.builder().build());
    String sansec =
        "Mozilla/5.0 (compatible; Sansec Security Monitor/1.0; +https://sansec.io/monitor)";
    assertCrawler(
        check(detectCrawler, sansec, null, false),
        "sansec/security-monitor",
        CrawlerMatch.UA_EXACT);
    assertCrawler(
        check(detectCrawler, "Twitterbot/1.0", null, true), "x/twitterbot", CrawlerMatch.UA_EXACT);
    assertCrawler(
        check(
            detectCrawler,
            "Slackbot-LinkExpanding 1.1 (+https://api.slack.com/robots)",
            null,
            true),
        "slack/slackbot-linkexpanding",
        CrawlerMatch.UA_PREFIX);
    assertCrawler(
        check(
            detectCrawler,
            WHATSAPP_IOS + "1234567890 CFNetwork/1498.700.2 Darwin/23.6.0",
            null,
            true),
        "user/whatsapp-ios",
        CrawlerMatch.UA_REGEXP);
    check(detectCrawler, WHATSAPP_IOS + "123 CFNetwork/1498.700.2 Darwin/23.6.0", null, false);
    assertCrawler(
        check(
            detectCrawler,
            IPHONE + " " + YANDEX_MOBILE + "3.0; +http://yandex.com/bots)",
            null,
            true),
        "yandex/yandexmobilebot",
        CrawlerMatch.UA_REGEXP);
    check(
        detectCrawler,
        IPHONE + " " + YANDEX_MOBILE + "3.0; +http://yandex.com/bots) X",
        null,
        false);
  }

  /// The Meta entries match only from Meta's network: a forged `User-Agent` from another or an
  /// unknown network is no Meta crawler, also not in the crawler headers
  @ParameterizedTest
  @CsvSource({
    "'facebookexternalhit/1.1 (+http://www.facebook.com/externalhit_uatext.php)', true",
    "facebookexternalhit/1.1, true",
    "'meta-externalagent/1.1 (+/documentation/sharing/webmasters/web-crawlers)', false",
  })
  public void metaEntriesRequireMetaAsn(String agent, boolean admitted) {
    DetectCrawler detectCrawler = new DetectCrawler(DetectCrawlerConfig.builder().build());
    String bot = agent.substring(0, agent.indexOf('/'));
    assertCrawler(
        checkFrom(detectCrawler, agent, IpTraits.builder().asn(META_ASN).build(), admitted),
        "meta/" + bot,
        CrawlerMatch.UA_PREFIX);
    assertCrawler(
        checkFrom(detectCrawler, agent, IpTraits.builder().asn(META_ASN + 1).build(), false),
        null,
        null);
    assertCrawler(checkFrom(detectCrawler, agent, IpTraits.EMPTY, false), null, null);
  }

  /// The autonomous system of Meta
  static final long META_ASN = 32934;

  /// An entry whose `require_asn` the address does not meet is passed over by each way to match,
  /// as if it did not exist: the next way decides, here the regexp of another entry
  @Test
  public void entryWithOtherAsnIsPassedOver(@TempDir Path list) throws Exception {
    String agent = "MyBot/1.0 (+http://example.com/bot)";
    writeEntry(list, "me", "exact", "{tier: 1, agent: \"" + agent + "\", require_asn: 64500}");
    writeEntry(list, "me", "prefix", "{tier: 1, prefix: MyBot/, require_asn: 64500}");
    writeEntry(
        list, "me", "fragment", "{tier: 1, fragment: \"http://example\", require_asn: 64500}");
    writeEntry(list, "me", "regexp", "{tier: 1, regexp: MyBot, require_asn: 64500}");
    writeEntry(list, "you", "anybot", "{tier: 3, regexp: Bot/}");
    DetectCrawler detectCrawler = ownList(list);
    IpTraits required = IpTraits.builder().asn(64500).build();
    assertCrawler(
        checkFrom(detectCrawler, agent, required, true), "me/exact", CrawlerMatch.UA_EXACT);
    assertCrawler(
        checkFrom(detectCrawler, agent, IpTraits.builder().asn(64501).build(), false),
        "you/anybot",
        CrawlerMatch.UA_REGEXP);
  }

  /// The start of the `User-Agent` of the WhatsApp iOS share extension, a ten digit build follows
  /// A `User-Agent` of Safari on an iPhone, which the Yandex mobile robot extends
  static final String IPHONE =
      "Mozilla/5.0 (iPhone; CPU iPhone OS 8_1 like Mac OS X) AppleWebKit/600.1.4 (KHTML, like"
          + " Gecko) Version/8.0 Mobile/12B411 Safari/600.1.4";

  /// The bot part of the `User-Agent` of the Yandex mobile robot up to its version
  static final String YANDEX_MOBILE = "(compatible; YandexMobileBot/";

  static final String WHATSAPP_IOS = "ShareExtension/";

  /// An own entry replaces the built-in one of the same crawler operator and bot
  @Test
  public void ownEntryReplacesBuiltin(@TempDir Path list) throws Exception {
    writeEntry(list, "x", "twitterbot", "{tier: 3, agent: Twitterbot/1.0}");
    DetectCrawler detectCrawler =
        new DetectCrawler(DetectCrawlerConfig.builder().crawlerDirectory(list.toString()).build());
    check(detectCrawler, "Twitterbot/1.0", null, false);
  }

  @Test
  public void missingDirectory(@TempDir Path dir) {
    String missing = dir.resolve("missing").toString();
    assertThatThrownBy(
            () ->
                new DetectCrawler(DetectCrawlerConfig.builder().crawlerDirectory(missing).build()))
        .hasStackTraceContaining("missing");
  }

  /// An invalid entry refuses the list, the error names the file: the fragment is matched as a
  /// part of the agent and must contain a URL, a way to match and the tier are required, an empty
  /// way to match would match every agent, a type must be a name, the documentation link must be
  /// a web URL, the ways of verification must be usable as written, and a mistyped key is not
  /// ignored
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "'{tier: 1, agent: MyBot/1.0, fragment: no-url}' | fragment must contain http",
        "'{tier: 1, types: [crawler]}'                   | needs agent, prefix, fragment or regexp",
        "'{tier: 1, agent: \"\"}'                         | agent is empty",
        "'{tier: 1, prefix: \"\"}'                        | prefix is empty",
        "'{tier: 1, regexp: \"\"}'                        | regexp is empty",
        "'{agent: MyBot/1.0}'                            | tier is missing or below 1",
        "'{tier: 0, agent: MyBot/1.0}'                   | tier is missing or below 1",
        "'{tier: 1, agent: MyBot/1.0, require_asn: 0}'   | require_asn 0 is below 1",
        "'{tier: 1, agent: MyBot/1.0, require_asn: -1}'  | require_asn -1 is below 1",
        "'{tier: 1, types: [a b], agent: MyBot/1.0}'     | type 'a b' is not visible ASCII",
        "'{tier: 1, agent: MyBot/1.0, fragmnet: http}'   | fragmnet",
        "'{tier: 1, agent: MyBot/1.0, info_url: example.com/bot}' | is no http or https URL",
        "'{tier: 1, agent: MyBot/1.0, info_url: \"ftp://example.com\"}' | is no http or https URL",
        "'{tier: 1, agent: MyBot/1.0, info_url: \"https:opaque\"}' | is no http or https URL",
        "'{tier: 1, agent: MyBot/1.0, info_url: \"http://exa mple\"}' | is no http or https URL",
        "'{tier: 1, agent: MyBot, verification: {reverse_dns: [.example.com]}}' | not a lowercase DNS",
        "'{tier: 1, agent: MyBot, verification: {reverse_dns: [Example.com]}}' | not a lowercase DNS",
        "'{tier: 1, agent: MyBot, verification: {reverse_dns: [com]}}' | not a lowercase DNS",
        "'{tier: 1, agent: MyBot, verification: {web_bot_auth: \"http://example.com\"}}' | no https",
        "'{tier: 1, agent: MyBot, verification: {web_bot_auth: \"https://example.com/\"}}' | no https",
        "'{tier: 1, agent: MyBot, verification: {web_bot_auth: \"https:opaque\"}}' | no https",
        "'{tier: 1, agent: MyBot, verification: {web_bot_auth: \"https://exa mple\"}}' | no https",
        "'{tier: 1, agent: MyBot, verification: {header: \"Ident: x\"}}' | is no header name",
        "'{tier: 1, agent: MyBot, verification: {reverse-dns: [example.com]}}' | reverse-dns",
      })
  public void invalidEntryIsRejected(String yaml, String message, @TempDir Path list)
      throws Exception {
    writeEntry(list, "me", "mybot", yaml);
    assertThatThrownBy(() -> ownList(list))
        .hasMessageContaining("Error reading crawler entry")
        .hasMessageContaining("mybot.yaml")
        .hasStackTraceContaining(message);
  }

  /// The documentation link and the other ways of verification are read as written, missing ones
  /// are empty
  @Test
  public void documentationAndVerification(@TempDir Path list) throws Exception {
    writeEntry(
        list,
        "me",
        "full",
        """
        tier: 2
        info_url: http://example.com/bot
        agent: FullBot
        verification:
          reverse_dns: [crawl.example.com, example.net]
          web_bot_auth: "https://example.com:8443"
          header: CRAWLER-IDENT
        """);
    writeEntry(list, "me", "mybot", MY_BOT);
    var entriesByName = DetectCrawler.readDirectory(list);
    CrawlerAgent full = entriesByName.get("me/full");
    assertThat(full.infoUrl()).isEqualTo("http://example.com/bot");
    assertThat(full.verification())
        .isEqualTo(
            new CrawlerVerification(
                List.of("crawl.example.com", "example.net"),
                "https://example.com:8443",
                "CRAWLER-IDENT"));
    CrawlerAgent plain = entriesByName.get("me/mybot");
    assertThat(plain.infoUrl()).isNull();
    assertThat(plain.verification()).isEqualTo(CrawlerVerification.NONE);
    assertThat(plain.verification().reverseDns()).isEmpty();
  }

  /// Entries that cannot be told apart, or a regexp that does not compile, refuse the list,
  /// naming the entries
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "'{tier: 1, agent: MyBot}'                 | have the same agent: MyBot",
        "'{tier: 1, prefix: MyBot}'                | have the same prefix: MyBot",
        "'{tier: 1, fragment: http://example.com}' | have the same fragment: http://example.com",
        "'{tier: 1, regexp: MyBot}'                | have the same regexp: MyBot",
      })
  public void sameValueOfTwoEntriesIsRejected(String yaml, String message, @TempDir Path list)
      throws Exception {
    writeEntry(list, "me", "mybot", yaml);
    writeEntry(list, "you", "yourbot", yaml);
    assertThatThrownBy(() -> ownList(list))
        .hasMessage("Crawler entries me/mybot and you/yourbot " + message);
  }

  @Test
  public void invalidRegexpIsRejected(@TempDir Path list) throws Exception {
    writeEntry(list, "me", "mybot", "{tier: 1, regexp: \"MyBot(\"}");
    assertThatThrownBy(() -> ownList(list))
        .hasMessage("Crawler entry me/mybot has an invalid regexp")
        .hasStackTraceContaining("Unclosed group");
  }

  /// Only `<operator>/<bot>.yaml` is an entry: a file directly in the list, a file of
  /// another type or a deeper directory is refused, not ignored. The error names the path that
  /// is not an entry.
  @ParameterizedTest
  @CsvSource({"mybot.yaml, mybot.yaml", "me/mybot.yml, mybot.yml", "me/deeper/mybot.yaml, deeper"})
  public void misplacedFileIsRejected(String file, String named, @TempDir Path list)
      throws Exception {
    writeEntry(list, "you", "yourbot", MY_BOT);
    Path path = list.resolve(file);
    Files.createDirectories(path.getParent());
    Files.writeString(path, MY_BOT);
    assertThatThrownBy(() -> ownList(list))
        .hasMessageContaining("Not a crawler entry")
        .hasMessageEndingWith(named);
  }

  /// The crawler operator and bot are reported in headers, they follow the name rule of the release
  @ParameterizedTest
  @CsvSource({"my operator, mybot, my operator", "me, 'my,bot', 'my,bot'"})
  public void entryNameIsChecked(String operator, String bot, String named, @TempDir Path list)
      throws Exception {
    writeEntry(list, operator, bot, MY_BOT);
    assertThatThrownBy(() -> ownList(list))
        .hasMessageContaining("Crawler entry name '" + named + "' is not visible ASCII");
  }

  /// In the fat JAR the built-in list is read from the JAR file
  @Test
  public void builtinListFromJar(@TempDir Path dir) throws Exception {
    Path jar = dir.resolve("edge.jar");
    try (var out = new JarOutputStream(Files.newOutputStream(jar))) {
      out.putNextEntry(
          new JarEntry(DetectCrawler.BUILTIN_DIRECTORY + "/me/mybot" + DetectCrawler.FILE_SUFFIX));
      out.write(MY_BOT.getBytes(StandardCharsets.UTF_8));
      out.closeEntry();
    }
    assertThat(DetectCrawler.readBuiltin(jar)).containsOnlyKeys("me/mybot");
  }

  /// The match header is set by the edge only, an unknown value is a bug
  @Test
  public void unknownMatchLabel() {
    assertThat(CrawlerMatch.ofLabel("ua-regexp")).isEqualTo(CrawlerMatch.UA_REGEXP);
    assertThatThrownBy(() -> CrawlerMatch.ofLabel("forged"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
