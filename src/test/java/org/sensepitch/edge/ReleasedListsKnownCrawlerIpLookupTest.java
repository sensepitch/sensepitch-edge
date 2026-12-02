package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/// Matching against the release fixture in `src/test/resources/sensepitch-known-crawlers/`, with
/// its `expectations.json` as the oracle, and the rejected zips, built in a temporary directory.
///
/// @author Jens Wilke
public class ReleasedListsKnownCrawlerIpLookupTest {

  static final String FIXTURE_DIRECTORY = "/sensepitch-known-crawlers";

  static final String VALID_META = "{\"version\": 1, \"tier\": 2}";

  static final String VALID_INFO =
      "{\"vendor\": \"example-v\", \"listname\": \"bot\", \"tier\": 1, \"tags\": [\"t1\", \"t2\"]}";

  static final ObjectMapper MAPPER = new ObjectMapper();

  /// Read once for the class, see the testing guidelines on fixtures
  static ReleasedListsKnownCrawlerIpLookup fixture;

  @TempDir Path dir;

  @BeforeAll
  static void readFixture() throws IOException {
    fixture = ReleasedListsKnownCrawlerIpLookup.read(fixtureDirectory(), new ConfigFiles());
  }

  static Path fixtureDirectory() {
    try {
      return Path.of(
          ReleasedListsKnownCrawlerIpLookupTest.class.getResource(FIXTURE_DIRECTORY).toURI());
    } catch (URISyntaxException e) {
      throw new IllegalStateException(e);
    }
  }

  /// One case per address of `expectations.json`: every list it matches, in order
  static Stream<Arguments> expectations() throws IOException {
    JsonNode root = MAPPER.readTree(fixtureDirectory().resolve("expectations.json").toFile());
    List<Arguments> cases = new ArrayList<>();
    for (JsonNode expectation : root) {
      List<String> matches = new ArrayList<>();
      for (JsonNode match : expectation.path("matches")) {
        matches.add(
            match.path("tier").asInt()
                + " "
                + match.path("vendor").asText()
                + "/"
                + match.path("listname").asText());
      }
      cases.add(Arguments.of(expectation.path("ip").asText(), matches));
    }
    return cases.stream();
  }

  @ParameterizedTest
  @MethodSource("expectations")
  void matchesTheExpectations(String ip, List<String> expectedMatches) {
    assertThat(names(fixture.allMatches(InetAddress.ofLiteral(ip))))
        .containsExactlyElementsOf(expectedMatches);
  }

  /// The oracle names the lists only, the types come from the `tags` of the `info` files
  @Test
  void feedsCarryTheTypesOfTheirInfo() {
    assertThat(fixture.allMatches(InetAddress.ofLiteral("192.0.2.64")))
        .containsExactly(
            new KnownCrawler(
                "example-ai",
                "user-fetcher",
                1,
                List.of("user-triggered-fetcher", "ai-search-crawler")),
            new KnownCrawler(
                "example-search",
                "crawler",
                1,
                List.of("search-engine-crawler", "mixed-pool", "seo-tool")));
  }

  /// The tier of `meta.json` counts, not the one of the `info` file; a single address is a host
  /// route; a list can hold overlapping prefixes and entries of other kinds, an address in two of
  /// them still matches the list once.
  @Test
  void tierFromMetaHostRoutesAndOverlapsWithinAFeed() throws IOException {
    writeZip(
        "a.zip",
        Map.of(
            "meta.json",
            VALID_META,
            "info/example-v/bot.json",
            VALID_INFO,
            "lists/example-v/bot.json",
            prefixes(
                "{\"ipv4Prefix\": \"192.0.2.7\"}",
                "{\"ipv6Prefix\": \"2001:db8::7\"}",
                "{\"ipv4Prefix\": \"198.51.100.0/24\"}",
                "{\"ipv4Prefix\": \"198.51.100.0/25\"}",
                "{\"service\": \"other\"}"),
            "lists/README.md",
            "not a list",
            "other.json",
            "{}"));
    var lists = ReleasedListsKnownCrawlerIpLookup.read(dir, new ConfigFiles());
    var crawler = new KnownCrawler("example-v", "bot", 2, List.of("t1", "t2"));
    assertThat(lists.allMatches(InetAddress.ofLiteral("192.0.2.7"))).containsExactly(crawler);
    assertThat(lists.allMatches(InetAddress.ofLiteral("192.0.2.8"))).isEmpty();
    assertThat(lists.allMatches(InetAddress.ofLiteral("2001:db8::7"))).containsExactly(crawler);
    assertThat(lists.allMatches(InetAddress.ofLiteral("2001:db8::8"))).isEmpty();
    assertThat(lists.allMatches(InetAddress.ofLiteral("198.51.100.1"))).containsExactly(crawler);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"vendor\":\"v\",\"listname\":\"bot\"}",
        "{\"vendor\":\"v\",\"listname\":\"bot\",\"tags\":[]}"
      })
  void missingOrEmptyTagsGiveAFeedWithoutTypes(String info) throws IOException {
    var entries = validZip(prefixes("{\"ipv4Prefix\": \"192.0.2.7\"}"));
    entries.put("info/example-v/bot.json", info);
    writeZip("tier.zip", entries);
    assertThat(
            ReleasedListsKnownCrawlerIpLookup.read(dir, new ConfigFiles())
                .allMatches(InetAddress.ofLiteral("192.0.2.7")))
        .containsExactly(new KnownCrawler("v", "bot", 2, List.of()));
  }

  /// The same list in two zips is one list with the prefixes of both, so it matches once
  @Test
  void sameFeedInTwoZipsIsOneFeed() throws IOException {
    writeZip("a.zip", validZip(prefixes("{\"ipv4Prefix\": \"192.0.2.0/24\"}")));
    writeZip("b.zip", validZip(prefixes("{\"ipv4Prefix\": \"192.0.2.0/25\"}")));
    assertThat(
            names(
                ReleasedListsKnownCrawlerIpLookup.read(dir, new ConfigFiles())
                    .allMatches(InetAddress.ofLiteral("192.0.2.1"))))
        .containsExactly("2 example-v/bot");
  }

  /// Only regular files named `*.zip` are read: a zip still being written under another name and
  /// a directory are ignored. An empty directory has no lists.
  @Test
  void emptyDirectoryAndOtherFilesMatchNothing() throws IOException {
    assertThat(
            ReleasedListsKnownCrawlerIpLookup.read(dir, new ConfigFiles())
                .allMatches(InetAddress.ofLiteral("192.0.2.1")))
        .isEmpty();
    Files.writeString(dir.resolve("next.zip.tmp"), "partial");
    Files.createDirectory(dir.resolve("old.zip"));
    assertThat(
            ReleasedListsKnownCrawlerIpLookup.read(dir, new ConfigFiles())
                .allMatches(InetAddress.ofLiteral("192.0.2.1")))
        .isEmpty();
  }

  @Test
  void missingDirectoryIsRejected() {
    assertThatThrownBy(
            () -> ReleasedListsKnownCrawlerIpLookup.read(dir.resolve("missing"), new ConfigFiles()))
        .isInstanceOf(IOException.class);
  }

  @Test
  void corruptZipIsRejected() throws IOException {
    Path zip = dir.resolve("tier1.zip");
    Files.writeString(zip, "this is not a zip file");
    assertThatThrownBy(() -> ReleasedListsKnownCrawlerIpLookup.read(dir, new ConfigFiles()))
        .isInstanceOf(IOException.class)
        .hasMessageStartingWith("Cannot read known crawler zip " + zip + ": ");
  }

  /// The most relevant list is the first of the lookup: the lower tier, then the vendor. Whether
  /// it is admitted is decided by [DetectCrawler], see [DetectCrawlerTest#admission].
  @ParameterizedTest
  @CsvSource(
      nullValues = "-",
      value = {
        "192.0.2.1, example-search/crawler",
        "192.0.2.64, example-ai/user-fetcher",
        "198.51.100.128, example-seo/audit",
        "2001:db8:4::abcd, example-train/bot",
        "192.0.2.128, -"
      })
  void lookupGivesTheMostRelevantCrawler(String ip, String expectedName) {
    KnownCrawler best = fixture.lookup(InetAddress.ofLiteral(ip));
    assertThat(best == null ? null : best.name()).isEqualTo(expectedName);
  }

  /// The configured directory. The zips are recorded as a listing of the directory, which the
  /// configuration watcher watches.
  @Test
  void readFromTheConfiguredDirectory() throws IOException {
    ConfigFiles files = new ConfigFiles();
    ReleasedListsKnownCrawlerIpLookup lists =
        ReleasedListsKnownCrawlerIpLookup.read(
            KnownCrawlersConfig.builder().directory(fixtureDirectory().toString()).build(), files);
    assertThat(lists.lookup(InetAddress.ofLiteral("198.51.100.1")).name())
        .isEqualTo("example-seo/audit");
    assertThat(files.snapshot().files())
        .containsOnlyKeys(fixtureDirectory().toAbsolutePath().resolve("*.zip"));
  }

  /// A configured directory without lists is an error, not a configuration that detects no
  /// crawler
  @Test
  void readRejectsADirectoryWithoutLists() throws IOException {
    Files.writeString(dir.resolve("next.zip.tmp"), "partial");
    assertThatThrownBy(
            () ->
                ReleasedListsKnownCrawlerIpLookup.read(
                    KnownCrawlersConfig.builder().directory(dir.toString()).build(),
                    new ConfigFiles()))
        .isInstanceOf(IOException.class)
        .hasMessage("No known crawler lists in " + dir + ", expected *.zip");
  }

  /// The release in the default scratch directory, not downloaded yet: a missing or empty
  /// directory is no error but no lists, and the listing is recorded, so the zips renamed in
  /// later reload the configuration; once there, the lists are read
  @Test
  void downloadedReleaseMayBeMissing() throws IOException {
    Path missing = dir.resolve("known-crawlers");
    ConfigFiles files = new ConfigFiles();
    assertThat(ReleasedListsKnownCrawlerIpLookup.readDownloaded(missing, files).isEmpty()).isTrue();
    assertThat(files.snapshot().files()).containsOnlyKeys(missing.resolve("*.zip"));
    Files.createDirectory(missing);
    assertThat(
            ReleasedListsKnownCrawlerIpLookup.readDownloaded(missing, new ConfigFiles()).isEmpty())
        .isTrue();
    assertThat(
            ReleasedListsKnownCrawlerIpLookup.readDownloaded(fixtureDirectory(), new ConfigFiles())
                .isEmpty())
        .isFalse();
  }

  /// Each zip is valid except for one entry, `null` removes it
  static Stream<Arguments> rejectedZips() {
    return Stream.of(
        Arguments.of("meta.json", null, "no meta.json"),
        Arguments.of(
            "meta.json", "{\"version\": 2, \"tier\": 1}", "unsupported meta.json version 2"),
        Arguments.of(
            "meta.json",
            "{\"version\": \"1\", \"tier\": 1}",
            "unsupported meta.json version \"1\""),
        Arguments.of("meta.json", "{\"tier\": 1}", "unsupported meta.json version"),
        Arguments.of("meta.json", "{\"version\": 1, \"tier\": 0}", "invalid meta.json tier 0"),
        Arguments.of(
            "meta.json", "{\"version\": 1, \"tier\": \"1\"}", "invalid meta.json tier \"1\""),
        Arguments.of("meta.json", "{\"version\": 1, ", "Unexpected end-of-input"),
        Arguments.of(
            "info/example-v/bot.json",
            null,
            "no info/example-v/bot.json for lists/example-v/bot.json"),
        Arguments.of(
            "info/example-v/bot.json",
            "{\"vendor\":\"v\",\"listname\":\"bot\",\"tags\":[\"bot\", 4]}",
            "info/example-v/bot.json: tags contains a non-string element"),
        Arguments.of(
            "info/example-v/bot.json",
            "{\"vendor\":\"v\",\"listname\":\"bot\",\"tags\":null}",
            "info/example-v/bot.json: tags must be an array of strings"),
        Arguments.of(
            "info/example-v/bot.json",
            "{\"vendor\":\"v\",\"listname\":\"bot\",\"tags\":\"bot\"}",
            "info/example-v/bot.json: tags must be an array of strings"),
        Arguments.of("info/example-v/bot.json", "{\"listname\": \"bot\"}", "info without vendor"),
        Arguments.of(
            "info/example-v/bot.json",
            "{\"vendor\": 1, \"listname\": \"bot\"}",
            "info without vendor"),
        Arguments.of(
            "info/example-v/bot.json",
            "{\"vendor\": \"\", \"listname\": \"bot\"}",
            "info without vendor"),
        Arguments.of("info/example-v/bot.json", "{\"vendor\": \"v\"}", "info without listname"),
        // names go into upstream headers and the plain text log as they are
        Arguments.of(
            "info/example-v/bot.json",
            "{\"vendor\": \"v/w\", \"listname\": \"bot\"}",
            "vendor 'v/w' is not visible ASCII without whitespace, ',' or '/'"),
        Arguments.of(
            "info/example-v/bot.json",
            "{\"vendor\": \"v\", \"listname\": \"my bot\"}",
            "listname 'my bot' is not visible ASCII without whitespace, ',' or '/'"),
        Arguments.of(
            "info/example-v/bot.json",
            "{\"vendor\":\"v\",\"listname\":\"bot\",\"tags\":[\"a,b\"]}",
            "tags 'a,b' is not visible ASCII without whitespace, ',' or '/'"),
        Arguments.of(
            "lists/example-v/bot.json",
            prefixes("{\"ipv4Prefix\": \"2001:db8::/32\"}"),
            "prefix 2001:db8::/32 is not an IPv4 address"),
        Arguments.of(
            "lists/example-v/bot.json",
            prefixes("{\"ipv6Prefix\": \"192.0.2.0/24\"}"),
            "prefix 192.0.2.0/24 is not an IPv6 address"),
        Arguments.of(
            "lists/example-v/bot.json",
            prefixes("{\"ipv4Prefix\": \"0.0.0.0/0\"}"),
            "prefix 0.0.0.0/0 has an invalid length"),
        Arguments.of(
            "lists/example-v/bot.json",
            prefixes("{\"ipv4Prefix\": \"192.0.2.0/33\"}"),
            "prefix 192.0.2.0/33 has an invalid length"),
        Arguments.of(
            "lists/example-v/bot.json",
            prefixes("{\"ipv6Prefix\": \"2001:db8::/129\"}"),
            "prefix 2001:db8::/129 has an invalid length"),
        Arguments.of(
            "lists/example-v/bot.json",
            prefixes("{\"ipv4Prefix\": \"192.0.2.0/x\"}"),
            "For input string: \"x\""),
        Arguments.of(
            "lists/example-v/bot.json",
            prefixes("{\"ipv4Prefix\": \"crawler.example\"}"),
            "crawler.example"));
  }

  /// The message names the zip and the problem, so the operator can fix it. A reload that fails
  /// this way keeps the lists it has.
  @ParameterizedTest
  @MethodSource("rejectedZips")
  void invalidZipIsRejected(String entry, String content, String expectedProblem)
      throws IOException {
    Map<String, String> entries = validZip(prefixes("{\"ipv4Prefix\": \"192.0.2.0/24\"}"));
    if (content == null) {
      entries.remove(entry);
    } else {
      entries.put(entry, content);
    }
    Path zip = writeZip("tier.zip", entries);
    assertThatThrownBy(() -> ReleasedListsKnownCrawlerIpLookup.read(dir, new ConfigFiles()))
        .isInstanceOf(IOException.class)
        .hasMessageStartingWith("Cannot read known crawler zip " + zip + ": ")
        .hasMessageContaining(expectedProblem);
  }

  /// A zip of tier 2 with the list `example-v/bot` and the given list
  static Map<String, String> validZip(String list) {
    Map<String, String> entries = new LinkedHashMap<>();
    entries.put("meta.json", VALID_META);
    entries.put("lists/example-v/bot.json", list);
    entries.put("info/example-v/bot.json", VALID_INFO);
    return entries;
  }

  /// A list in the release format with the given prefix entries
  static String prefixes(String... entries) {
    return "{\"prefixes\": [" + String.join(", ", entries) + "]}";
  }

  Path writeZip(String name, Map<String, String> entries) throws IOException {
    Path zip = dir.resolve(name);
    try (OutputStream out = Files.newOutputStream(zip);
        ZipOutputStream zipOut = new ZipOutputStream(out)) {
      for (var entry : entries.entrySet()) {
        zipOut.putNextEntry(new ZipEntry(entry.getKey()));
        zipOut.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
        zipOut.closeEntry();
      }
    }
    return zip;
  }

  /// `<tier> <vendor>/<listname>`, as the oracle names the lists
  static List<String> names(List<KnownCrawler> crawlers) {
    return crawlers.stream().map(f -> f.tier() + " " + f.vendor() + "/" + f.listName()).toList();
  }
}
