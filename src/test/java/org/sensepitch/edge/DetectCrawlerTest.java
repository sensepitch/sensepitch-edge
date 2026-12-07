package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpVersion;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/// @author Jens Wilke
public class DetectCrawlerTest {

  @Test
  public void testCrawlerTsv() throws Exception {
    DetectCrawler detectCrawler = new DetectCrawler(DetectCrawlerConfig.builder().build());
    assertThat(checkBypass(detectCrawler, "Any")).isFalse();
    assertThat(checkBypass(detectCrawler, null)).isFalse();
    assertThat(checkBypass(detectCrawler, "Twitterbot/1.0")).isTrue();
    assertThat(checkBypass(detectCrawler, "+http://www.facebook.com/externalhit_uatext.php"))
        .isTrue();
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

  static final String TSV_HEADER =
      "organization\tcategory\tASN\tremark\tfragment-agent-match\tagent-match\n";

  /// An own crawler list replaces the built-in one.
  @Test
  public void ownTsvWithoutBuiltinDatabase(@TempDir Path dir) throws Exception {
    Path tsv = dir.resolve("crawlers.tsv");
    Files.writeString(tsv, TSV_HEADER + "Me\tcrawler\t\t\t\tMyBot/1.0\n");
    DetectCrawler detectCrawler =
        new DetectCrawler(
            DetectCrawlerConfig.builder()
                .disableBuiltinDatabase(true)
                .crawlerTsv(tsv.toString())
                .build());
    assertThat(checkBypass(detectCrawler, "MyBot/1.0")).isTrue();
    assertThat(checkBypass(detectCrawler, "Twitterbot/1.0")).isFalse();
  }

  @Test
  public void missingTsvFile(@TempDir Path dir) {
    String missing = dir.resolve("missing.tsv").toString();
    assertThatThrownBy(
            () -> new DetectCrawler(DetectCrawlerConfig.builder().crawlerTsv(missing).build()))
        .hasStackTraceContaining("missing.tsv");
  }

  /// The fragment is matched as a part of the agent and must contain a URL.
  @Test
  public void fragmentWithoutUrlIsRejected(@TempDir Path dir) throws Exception {
    Path tsv = dir.resolve("crawlers.tsv");
    Files.writeString(tsv, TSV_HEADER + "Me\tcrawler\t\t\tno-url\tMyBot/1.0\n");
    assertThatThrownBy(
            () ->
                new DetectCrawler(
                    DetectCrawlerConfig.builder()
                        .disableBuiltinDatabase(true)
                        .crawlerTsv(tsv.toString())
                        .build()))
        .hasMessageContaining("Error reading TSV row 0")
        .hasStackTraceContaining("fragment must contain http");
  }
}
