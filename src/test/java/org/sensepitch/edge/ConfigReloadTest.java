package org.sensepitch.edge;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.InstanceOfAssertFactories.STRING;
import static org.sensepitch.edge.TestingParameters.EVENT_TIMEOUT;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import net.serenitybdd.junit5.SerenityJUnit5Extension;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

/// Reload of the configuration at runtime, see [Proxy#reload(ProxyConfig)]
///
/// @author Jens Wilke
@ExtendWith(SerenityJUnit5Extension.class)
class ConfigReloadTest {

  static final SslConfig TEST_SSL =
      SslConfig.builder()
          .keyPath("classpath:ssl/test.key")
          .certPath("classpath:ssl/test.crt")
          .build();

  /// A second certificate, for a context of its own: an equal [SslConfig] shares the context
  static final SslConfig OTHER_SSL =
      SslConfig.builder()
          .certPath("classpath:letsencrypt/live/example.org/fullchain.pem")
          .keyPath("classpath:letsencrypt/live/example.org/privkey.pem")
          .build();

  static final ProxyConfig CONFIG =
      ProxyConfig.builder()
          .listen(ListenConfig.builder().ssl(TEST_SSL).build())
          .unservicedHost(
              UnservicedHostConfig.builder().defaultLocation("https://sensepitch.io").build())
          .protection(ProtectionConfig.builder().disable(true).build())
          .sites(sites("a.com", response("A")))
          .metrics(MetricsConfig.builder().disabled(true).build())
          .build();

  @RegisterExtension LogCapture logs = new LogCapture();

  CompleteTest.Steps steps = new CompleteTest.Steps().given_initialized_proxy_with(CONFIG);

  @AfterEach
  void finish() {
    steps.finish_and_check_for_leaks();
  }

  static SiteConfig response(String text) {
    return SiteConfig.builder().response(ResponseConfig.builder().text(text).build()).build();
  }

  static SiteConfig upstream(UpstreamConfig upstream) {
    return SiteConfig.builder().upstream(upstream).build();
  }

  static UpstreamConfig target(String target) {
    return UpstreamConfig.builder().target(target).build();
  }

  /// Sites in the given order, so the YAML dump is stable
  static Map<String, SiteConfig> sites(Object... keyAndSite) {
    Map<String, SiteConfig> map = new LinkedHashMap<>();
    for (int i = 0; i < keyAndSite.length; i += 2) {
      map.put((String) keyAndSite[i], (SiteConfig) keyAndSite[i + 1]);
    }
    return map;
  }

  boolean reload(ProxyConfig cfg) {
    return steps.proxy.reload(cfg).applied();
  }

  @Test
  void reloadWithoutListenIsRejected() {
    ReloadResult result = steps.proxy.reload(CONFIG.toBuilder().listen(null).build());
    assertThat(result.applied()).isFalse();
    assertThat(result.message()).contains("Missing listen configuration");
    steps.when_requesting("a.com", "/").then_expect_content("A");
  }

  /// A changed request log takes effect for the following requests, without a restart warning
  @Test
  void requestLogIsReloaded() {
    steps.when_requesting("a.com", "/");
    assertThat(
            reload(
                CONFIG.toBuilder()
                    .requestLog(RequestLogConfig.builder().plainText(true).build())
                    .build()))
        .isTrue();
    steps.when_requesting("a.com", "/");
    assertThat(reload(CONFIG)).isTrue();
    steps.when_requesting("a.com", "/");
    assertThat(steps.requestLog.lines()).hasSize(3);
    assertThat(steps.requestLog.lines().get(0)).startsWith("{");
    assertThat(steps.requestLog.lines().get(1)).startsWith("RQ0 ");
    assertThat(steps.requestLog.lines().get(2)).startsWith("{");
    assertThat(logs.messages(Proxy.class))
        .noneSatisfy(m -> assertThat(m).contains("'requestLog' needs a restart"));
  }

  /// An invalid request log rejects the reload, it would otherwise prevent the next start. The
  /// active request log continues. One example of the reload path; the rules of the request log
  /// configuration are in [RequestLoggerFactoryTest] and [OtlpRetryConfigBDDTest].
  @Test
  void invalidRequestLogRejectsReload() {
    ProxyConfig broken =
        CONFIG.toBuilder()
            .requestLog(
                RequestLogConfig.builder()
                    .destinations(
                        List.of(
                            RequestLogDestinationConfig.builder()
                                .type("otlp")
                                .otlp(OtlpConfig.builder().build())
                                .build()))
                    .build())
            .build();
    ReloadResult result = steps.proxy.reload(broken);
    assertThat(result.applied()).isFalse();
    assertThat(result.message()).contains("endpoint missing");
    steps.when_requesting("a.com", "/");
    assertThat(steps.requestLog.lines()).singleElement().asString().startsWith("{");
  }

  @Test
  void keepAliveConnectionUsesNewConfigOnNextRequest() {
    steps.when_requesting("a.com", "/").then_expect_content("A");
    var channel = steps.ingressChannel;
    assertThat(reload(CONFIG.toBuilder().sites(sites("a.com", response("B"))).build())).isTrue();
    steps.when_requesting("a.com", "/").then_expect_content("B");
    assertThat(steps.ingressChannel).isSameAs(channel);
  }

  /// A header group switched off by a reload is left out from the next request on the same
  /// connection on, and switched on again by the next reload, without a restart warning. What is
  /// left out is tested in [UpstreamHeadersTest].
  @Test
  void upstreamHeaderGroupSwitchedOffByReload() {
    steps.when_requesting("a.com", "/").then_expect_content("A");
    var channel = steps.ingressChannel;
    assertThat(removedHeadersOfTheLastRequest()).isEmpty();
    UpstreamHeaderGroupConfig off = UpstreamHeaderGroupConfig.builder().disabled(true).build();
    assertThat(
            reload(
                CONFIG.toBuilder()
                    .sites(sites("a.com", response("A"), "b.com", upstream(target("b:80"))))
                    .upstreamHeaders(UpstreamHeadersConfig.builder().crawler(off).build())
                    .build()))
        .isTrue();
    steps.when_requesting("a.com", "/").then_expect_content("A");
    assertThat(steps.ingressChannel).isSameAs(channel);
    assertThat(removedHeadersOfTheLastRequest())
        .containsExactlyElementsOf(UpstreamHeadersConfig.CRAWLER_HEADERS);
    // a site with an upstream target, without connecting to it
    var request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/");
    var handler =
        steps.proxy.state().siteSelector().getSuppliers(request, "b.com").proxySupplier().get();
    assertThat(((DownstreamHandler) handler).removedHeaders())
        .containsExactlyElementsOf(UpstreamHeadersConfig.CRAWLER_HEADERS);
    assertThat(reload(CONFIG)).isTrue();
    steps.when_requesting("a.com", "/");
    assertThat(removedHeadersOfTheLastRequest()).isEmpty();
    assertThat(logs.messages(Proxy.class)).noneSatisfy(m -> assertThat(m).contains("restart"));
  }

  /// The headers the [DownstreamHandler] the site selection added for the last request does not
  /// send to the upstream
  private List<String> removedHeadersOfTheLastRequest() {
    return steps.ingressChannel.pipeline().get(DownstreamHandler.class).removedHeaders();
  }

  @Test
  void hostsAddedAndRemoved() {
    // unknown host
    steps.when_requesting("b.com", "/").then_the_response_status_is(HttpResponseStatus.BAD_REQUEST);
    reload(
        CONFIG.toBuilder()
            .listen(CONFIG.listen().toBuilder().hosts(List.of("a.com")).build())
            .sites(sites("b.com", response("B")))
            .build());
    steps.when_requesting("b.com", "/").then_expect_content("B");
    // still known via listen.hosts, but no longer serviced
    steps
        .when_requesting("a.com", "/")
        .then_the_response_status_is(HttpResponseStatus.TEMPORARY_REDIRECT)
        .then_the_response_location_header_is("https://sensepitch.io");
  }

  @Test
  void invalidConfigKeepsActiveConfig() {
    ProxyConfig unknownRef =
        CONFIG.toBuilder()
            .sites(sites("a.com", upstream(UpstreamConfig.builder().ref("missing").build())))
            .build();
    assertThat(steps.proxy.reload(unknownRef))
        .isEqualTo(ReloadResult.rejected("Configuration rejected: unknown upstream ref: missing"));
    ProxyConfig missingCert =
        CONFIG.toBuilder()
            .listen(
                CONFIG.listen().toBuilder()
                    .ssl(
                        SslConfig.builder()
                            .keyPath("/missing.key")
                            .certPath("/missing.crt")
                            .build())
                    .build())
            .build();
    assertThat(reload(missingCert)).isFalse();
    assertThat(logs.errors())
        .extracting(LogCapture.Entry::message)
        .anyMatch(m -> m.contains("unknown upstream ref: missing"))
        .allMatch(m -> m.startsWith("Configuration rejected"))
        .hasSize(2);
    steps.when_requesting("a.com", "/").then_expect_content("A");
  }

  /// A value a record refuses in the configuration file names the record, its line and the reason
  /// in the rejected reload: as the watcher, wired as in [Main], reports it, and as `POST /reload`
  /// answers it through [ConfigFileWatcher#forceReload()]. The active configuration stays.
  @Test
  void refusedValueIsNamedInTheRejectedReload(@TempDir Path dir) throws Exception {
    Path configFile =
        Files.writeString(
            dir.resolve("config.yaml"),
            "listen:\n  connection:\n    maxHeaderSize: 0\n" + ConfigFileWatcher.END_MARKER);
    String expected =
        "Configuration reload failed: java.lang.IllegalArgumentException: "
            + "Invalid ConnectionConfig in line 3: maxHeaderSize must be at least 1, was 0";
    try (ConfigFileWatcher watcher = new ConfigFileWatcher(configFile)) {
      watcher.start(
          content -> steps.proxy.reload(Main.parseConfig(content)), steps.proxy::referencedFiles);
      assertThat(watcher.forceReload()).isEqualTo(ReloadResult.rejected(expected));
    }
    assertThat(logs.errors())
        .extracting(LogCapture.Entry::message)
        .containsOnly(
            "Configuration reload failed, keeping the active configuration: "
                + expected.substring("Configuration reload failed: ".length()));
    steps.when_requesting("a.com", "/").then_expect_content("A");
  }

  /// Two admission token generators with the same prefix would replace each other; the reload is
  /// rejected without naming the secrets, the active configuration stays.
  @Test
  void duplicateTokenGeneratorPrefixIsRejected(@TempDir Path dir) throws Exception {
    Path configFile =
        Files.writeString(
            dir.resolve("config.yaml"),
            """
            protection:
              deflector:
                tokenGenerators:
                  - prefix: X
                    secret:
                      value: first-admission-key
                  - prefix: X
                    secret:
                      value: second-admission-key
            """
                + ConfigFileWatcher.END_MARKER);
    String expected =
        "Configuration reload failed: java.lang.IllegalArgumentException: "
            + "Invalid DeflectorConfig in line 3: tokenGenerators[1].prefix is the same as"
            + " tokenGenerators[0].prefix, the prefix selects the generator";
    try (ConfigFileWatcher watcher = new ConfigFileWatcher(configFile)) {
      watcher.start(
          content -> steps.proxy.reload(Main.parseConfig(content)), steps.proxy::referencedFiles);
      assertThat(watcher.forceReload()).isEqualTo(ReloadResult.rejected(expected));
    }
    assertThat(logs.errors())
        .extracting(LogCapture.Entry::message)
        .containsOnly(
            "Configuration reload failed, keeping the active configuration: "
                + expected.substring("Configuration reload failed: ".length()))
        .noneMatch(m -> m.contains("admission-key"));
    steps.when_requesting("a.com", "/").then_expect_content("A");
  }

  @Test
  void unchangedUpstreamsAreKept() {
    ProxyConfig cfg =
        CONFIG.toBuilder()
            .upstreams(Map.of("shared", target("shared:80")))
            .upstream(target("default:80"))
            .sites(
                sites(
                    "a.com", upstream(target("same:80")),
                    "b.com", upstream(target("same:80")),
                    "c.com", upstream(UpstreamConfig.builder().ref("shared").build())))
            .build();
    assertThat(reload(cfg)).isTrue();
    EdgeState first = steps.proxy.state();
    Upstream a = first.upstreams().lookup("sites.a.com.upstream");
    Upstream b = first.upstreams().lookup("sites.b.com.upstream");
    Upstream shared = first.upstreams().lookup("upstreams.shared");
    Upstream defaultUpstream = first.upstreams().lookup("upstream");
    assertThat(a).isNotNull().isNotSameAs(b);
    assertThat(shared).isNotNull();
    assertThat(defaultUpstream).isNotNull();
    assertThat(first.upstreams().lookup("sites.c.com.upstream")).isNull();

    ProxyConfig changed =
        cfg.toBuilder()
            .sites(
                sites(
                    "a.com", upstream(target("same:80")),
                    "b.com", upstream(target("other:80")),
                    "c.com", upstream(UpstreamConfig.builder().ref("shared").build())))
            .build();
    assertThat(reload(changed)).isTrue();
    EdgeState second = steps.proxy.state();
    assertThat(second.upstreams().lookup("sites.a.com.upstream")).isSameAs(a);
    assertThat(second.upstreams().lookup("sites.b.com.upstream")).isNotSameAs(b);
    assertThat(second.upstreams().lookup("upstreams.shared")).isSameAs(shared);
    assertThat(second.upstreams().lookup("upstream")).isSameAs(defaultUpstream);
  }

  /// The config id identifies the configuration: equal for an unchanged one, different after a
  /// change
  @Test
  void configIdChangesWithTheConfiguration() {
    String first = steps.proxy.state().configId();
    assertThat(first).matches("[0-9a-f]{16}");
    reload(CONFIG);
    assertThat(steps.proxy.state().configId()).as("unchanged").isEqualTo(first);
    reload(CONFIG.toBuilder().sites(sites("a.com", response("changed"))).build());
    assertThat(steps.proxy.state().configId()).isNotEqualTo(first);
    // computed from the configuration with the map keys injected, as on every node
    assertThat(EdgeState.configId(steps.proxy.state().config()))
        .as("same id on another node")
        .isEqualTo(steps.proxy.state().configId());
  }

  @Test
  void ipLookupOnlyRebuiltWhenChanged() {
    IpTraitsLookup none = steps.proxy.state().ipTraitsLookup();
    ProxyConfig withLookup = CONFIG.toBuilder().ipLookup(IpLookupConfig.builder().build()).build();
    reload(withLookup);
    IpTraitsLookup lookup = steps.proxy.state().ipTraitsLookup();
    assertThat(lookup).isNotSameAs(none);
    reload(withLookup.toBuilder().sites(sites("a.com", response("B"))).build());
    assertThat(steps.proxy.state().ipTraitsLookup()).isSameAs(lookup);
  }

  /// The configured known crawler lists name the crawler of an address. A reload with a directory
  /// without lists is rejected and the active lists stay. Without the configuration no address is
  /// a crawler, with a warning.
  @Test
  void knownCrawlerListsNameTheCrawlerOfAnAddress(@TempDir Path empty) throws Exception {
    InetAddress crawler = InetAddress.ofLiteral("192.0.2.1");
    ProxyConfig withKnownCrawlers =
        CONFIG.toBuilder()
            .ipLookup(
                IpLookupConfig.builder()
                    .knownCrawlers(
                        KnownCrawlersConfig.builder()
                            .directory(
                                ReleasedListsKnownCrawlerIpLookupTest.fixtureDirectory().toString())
                            .build())
                    .build())
            .build();
    assertThat(reload(withKnownCrawlers)).isTrue();
    IpTraitsLookup known = steps.proxy.state().ipTraitsLookup();
    assertThat(known.lookup(crawler).crawler().name()).isEqualTo("example-search/crawler");
    assertThat(logs.messages(EdgeState.class)).isEmpty();
    ReloadResult rejected =
        steps.proxy.reload(
            withKnownCrawlers.toBuilder()
                .ipLookup(
                    IpLookupConfig.builder()
                        .knownCrawlers(
                            KnownCrawlersConfig.builder().directory(empty.toString()).build())
                        .build())
                .build());
    assertThat(rejected.applied()).isFalse();
    assertThat(rejected.message()).contains("No known crawler lists in " + empty);
    assertThat(steps.proxy.state().ipTraitsLookup()).isSameAs(known);
    assertThat(steps.proxy.metrics().knownCrawlersRejectedCounter.get()).isEqualTo(1);
    assertThat(reload(CONFIG.toBuilder().ipLookup(IpLookupConfig.builder().build()).build()))
        .isTrue();
    assertThat(steps.proxy.state().ipTraitsLookup().lookup(crawler).crawler()).isNull();
    assertThat(logs.messages(EdgeState.class))
        .containsExactly(EdgeState.NO_CRAWLER_IP_LISTS_WARNING);
  }

  /// The configuration watcher reloads the known crawler lists when a zip is renamed into their
  /// directory. A broken zip is rejected and counted, the active lists stay; removing it reloads
  /// again.
  @Test
  void knownCrawlerZipsAreReloadedByTheWatcher(@TempDir Path dir) throws Exception {
    Path fixture = ReleasedListsKnownCrawlerIpLookupTest.fixtureDirectory();
    Path crawlers = Files.createDirectory(dir.resolve("crawlers"));
    Files.copy(
        fixture.resolve("sensepitch-known-crawlers-tier1.zip"), crawlers.resolve("tier1.zip"));
    ProxyConfig withKnownCrawlers =
        CONFIG.toBuilder()
            .ipLookup(
                IpLookupConfig.builder()
                    .knownCrawlers(
                        KnownCrawlersConfig.builder().directory(crawlers.toString()).build())
                    .build())
            .build();
    assertThat(reload(withKnownCrawlers)).isTrue();
    InetAddress tier2Crawler = InetAddress.ofLiteral("198.51.100.1");
    assertThat(steps.proxy.state().ipTraitsLookup().lookup(tier2Crawler).crawler()).isNull();
    BlockingQueue<ReloadResult> results = new LinkedBlockingQueue<>();
    try (ConfigFileWatcher ignored = startWatcher(dir, withKnownCrawlers, results)) {
      renameInto(
          crawlers,
          "tier2.zip",
          Files.readAllBytes(fixture.resolve("sensepitch-known-crawlers-tier2.zip")));
      assertThat(results.poll(EVENT_TIMEOUT.toNanos(), NANOSECONDS))
          .isEqualTo(ReloadResult.APPLIED);
      IpTraitsLookup withTier2 = steps.proxy.state().ipTraitsLookup();
      assertThat(withTier2.lookup(tier2Crawler).crawler().name()).isEqualTo("example-seo/audit");
      Path broken = renameInto(crawlers, "tier3.zip", "not a zip".getBytes(UTF_8));
      ReloadResult rejected = results.poll(EVENT_TIMEOUT.toNanos(), NANOSECONDS);
      assertThat(rejected).isNotNull();
      assertThat(rejected.applied()).isFalse();
      assertThat(rejected.message()).contains("Cannot read known crawler zip " + broken);
      assertThat(steps.proxy.state().ipTraitsLookup()).isSameAs(withTier2);
      assertThat(steps.proxy.metrics().knownCrawlersRejectedCounter.get()).isEqualTo(1);
      Files.delete(broken);
      assertThat(results.poll(EVENT_TIMEOUT.toNanos(), NANOSECONDS))
          .isEqualTo(ReloadResult.APPLIED);
      assertThat(steps.proxy.state().ipTraitsLookup().lookup(tier2Crawler).crawler().name())
          .isEqualTo("example-seo/audit");
    }
  }

  /// Starts a [ConfigFileWatcher] on a configuration file in `dir` that reloads `cfg` and watches
  /// [Proxy#referencedFiles()], as [Main] does; each result of a reload goes to `results`
  ConfigFileWatcher startWatcher(Path dir, ProxyConfig cfg, BlockingQueue<ReloadResult> results)
      throws IOException {
    Path configFile = Files.writeString(dir.resolve("config.yaml"), ConfigFileWatcher.END_MARKER);
    ConfigFileWatcher watcher = new ConfigFileWatcher(configFile);
    watcher.start(
        content -> {
          ReloadResult result = steps.proxy.reload(cfg);
          results.add(result);
          return result;
        },
        steps.proxy::referencedFiles);
    return watcher;
  }

  /// Writes a file under a temporary name and renames it into place, replacing an existing one,
  /// as a downloader does
  static Path renameInto(Path directory, String name, byte[] content) throws IOException {
    Path tmp = Files.write(directory.resolve(name + ".tmp"), content);
    return Files.move(
        tmp,
        directory.resolve(name),
        StandardCopyOption.REPLACE_EXISTING,
        StandardCopyOption.ATOMIC_MOVE);
  }

  /// Writes an IP database with one country under a temporary name and renames it over
  /// `database`, as the downloader sidecar of `TODO.md` Kubernetes item 13 will
  static void renameDatabaseInto(Path database, String countryCode) throws IOException {
    Path tmp = database.resolveSibling(database.getFileName() + ".tmp");
    TinyMmdb.writeCountry(tmp, countryCode);
    Files.move(tmp, database, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }

  /// A reload rejected for a missing IP database records the file, so the running watcher
  /// reloads when the database is renamed into place, without a `reload` call
  @Test
  void missingIpDatabaseIsWatched(@TempDir Path dir) throws Exception {
    Path database = dir.resolve("missing.mmdb");
    ProxyConfig withDatabase =
        CONFIG.toBuilder()
            .ipLookup(
                IpLookupConfig.builder()
                    .ipInfo(IpInfoConfig.builder().path(database.toString()).build())
                    .build())
            .build();
    assertThat(reload(withDatabase)).isFalse();
    assertThat(steps.proxy.referencedFiles())
        .containsEntry(database.toAbsolutePath(), ConfigFiles.Fingerprint.ABSENT);
    BlockingQueue<ReloadResult> results = new LinkedBlockingQueue<>();
    try (ConfigFileWatcher ignored = startWatcher(dir, withDatabase, results)) {
      renameDatabaseInto(database, "DE");
      assertThat(results.poll(EVENT_TIMEOUT.toNanos(), NANOSECONDS))
          .isEqualTo(ReloadResult.APPLIED);
    }
    assertThat(steps.proxy.state().ipTraitsLookup().lookup(InetAddress.ofLiteral("192.0.2.1")))
        .extracting(IpTraits::isoCountry)
        .isEqualTo("DE");
  }

  /// The running watcher opens a new IP database renamed into its directory, the way the
  /// downloader sidecar of `TODO.md` Kubernetes item 13 updates a shared volume, without a
  /// `reload` call. A file that is no database, or a truncated one, is rejected with its path and
  /// the active lookup stays; a valid database renamed in afterwards applies again.
  @Test
  void renamedIpDatabaseIsReloadedByTheWatcher(@TempDir Path dir) throws Exception {
    Path volume = Files.createDirectory(dir.resolve("ipinfo"));
    Path database = volume.resolve("ipinfo.mmdb");
    TinyMmdb.writeCountry(database, "DE");
    ProxyConfig withDatabase =
        CONFIG.toBuilder()
            .ipLookup(
                IpLookupConfig.builder()
                    .ipInfo(IpInfoConfig.builder().path(database.toString()).build())
                    .build())
            .build();
    assertThat(reload(withDatabase)).isTrue();
    InetAddress address = InetAddress.ofLiteral("192.0.2.1");
    IpTraitsLookup first = steps.proxy.state().ipTraitsLookup();
    assertThat(first.lookup(address).isoCountry()).isEqualTo("DE");
    BlockingQueue<ReloadResult> results = new LinkedBlockingQueue<>();
    try (ConfigFileWatcher ignored = startWatcher(dir, withDatabase, results)) {
      renameDatabaseInto(database, "FR");
      assertThat(results.poll(EVENT_TIMEOUT.toNanos(), NANOSECONDS))
          .isEqualTo(ReloadResult.APPLIED);
      IpTraitsLookup renamed = steps.proxy.state().ipTraitsLookup();
      assertThat(renamed).isNotSameAs(first);
      assertThat(renamed.lookup(address).isoCountry()).isEqualTo("FR");
      byte[] valid = Files.readAllBytes(database);
      renameInto(volume, "ipinfo.mmdb", "not a database".getBytes(UTF_8));
      ReloadResult broken = results.poll(EVENT_TIMEOUT.toNanos(), NANOSECONDS);
      assertThat(broken).isNotNull();
      assertThat(broken.applied()).isFalse();
      assertThat(broken.message()).contains("Cannot read IP database " + database + ": ");
      assertThat(steps.proxy.state().ipTraitsLookup()).isSameAs(renamed);
      renameInto(volume, "ipinfo.mmdb", Arrays.copyOf(valid, valid.length / 2));
      ReloadResult truncated = results.poll(EVENT_TIMEOUT.toNanos(), NANOSECONDS);
      assertThat(truncated).isNotNull();
      assertThat(truncated.applied()).isFalse();
      assertThat(truncated.message())
          .as("names the file the downloader left broken")
          .contains("Cannot read IP database " + database + ": newLimit > capacity");
      assertThat(steps.proxy.state().ipTraitsLookup()).isSameAs(renamed);
      assertThat(renamed.lookup(address).isoCountry())
          .as("the active lookup still reads its own file")
          .isEqualTo("FR");
      renameDatabaseInto(database, "NL");
      assertThat(results.poll(EVENT_TIMEOUT.toNanos(), NANOSECONDS))
          .isEqualTo(ReloadResult.APPLIED);
      assertThat(steps.proxy.state().ipTraitsLookup().lookup(address).isoCountry()).isEqualTo("NL");
    }
  }

  /// An IP database whose directory does not exist yet is applied by the watcher when the
  /// directory is renamed into place with the database, without a reload call: the watcher
  /// watches the nearest existing ancestor until the directory appears
  @Test
  void ipDatabaseInMissingDirectoryIsAppliedByTheWatcher(@TempDir Path dir) throws Exception {
    Path database = dir.resolve("ipdb/ipinfo.mmdb");
    ProxyConfig withDatabase =
        CONFIG.toBuilder()
            .ipLookup(
                IpLookupConfig.builder()
                    .ipInfo(IpInfoConfig.builder().path(database.toString()).build())
                    .build())
            .build();
    assertThat(reload(withDatabase)).isFalse();
    Path configFile =
        Files.writeString(
            Files.createDirectory(dir.resolve("conf")).resolve("config.yaml"),
            ConfigFileWatcher.END_MARKER);
    BlockingQueue<ReloadResult> results = new LinkedBlockingQueue<>();
    try (ConfigFileWatcher watcher = new ConfigFileWatcher(configFile)) {
      watcher.start(
          content -> {
            ReloadResult result = steps.proxy.reload(withDatabase);
            results.add(result);
            return result;
          },
          steps.proxy::referencedFiles);
      Path prepared = Files.createDirectory(dir.resolve("prepared"));
      TinyMmdb.writeCountry(prepared.resolve("ipinfo.mmdb"), "FR");
      Files.move(prepared, dir.resolve("ipdb"), StandardCopyOption.ATOMIC_MOVE);
      assertThat(results.poll(EVENT_TIMEOUT.toNanos(), NANOSECONDS))
          .isEqualTo(ReloadResult.APPLIED);
      assertThat(
              steps
                  .proxy
                  .state()
                  .ipTraitsLookup()
                  .lookup(InetAddress.getByName("192.0.2.1"))
                  .isoCountry())
          .isEqualTo("FR");
    }
  }

  /// A database rotated at the same path is opened again, although `ipLookup` is unchanged; an
  /// unchanged database is kept
  @Test
  void rotatedIpDatabaseIsOpenedAgain(@TempDir Path dir) throws Exception {
    Path database = dir.resolve("ipinfo.mmdb");
    TinyMmdb.writeCountry(database, "DE");
    ProxyConfig withDatabase =
        CONFIG.toBuilder()
            .ipLookup(
                IpLookupConfig.builder()
                    .ipInfo(IpInfoConfig.builder().path(database.toString()).build())
                    .build())
            .build();
    InetAddress address = InetAddress.getByName("192.0.2.1");
    assertThat(reload(withDatabase)).isTrue();
    IpTraitsLookup first = steps.proxy.state().ipTraitsLookup();
    assertThat(first.lookup(address).isoCountry()).isEqualTo("DE");
    assertThat(steps.proxy.referencedFiles()).containsKey(database.toAbsolutePath());
    assertThat(reload(withDatabase)).isTrue();
    assertThat(steps.proxy.state().ipTraitsLookup()).isSameAs(first);
    assertThat(first.lookup(address).isoCountry())
        .as("an unchanged lookup is kept open")
        .isEqualTo("DE");
    Path tmp = dir.resolve("tmp.mmdb");
    TinyMmdb.writeCountry(tmp, "FR");
    Files.move(tmp, database, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    assertThat(reload(withDatabase)).isTrue();
    assertThat(steps.proxy.state().ipTraitsLookup()).isNotSameAs(first);
    assertThat(steps.proxy.state().ipTraitsLookup().lookup(address).isoCountry()).isEqualTo("FR");
    assertThat(logs.messages(EdgeState.class))
        .as("warned when the lookup without crawler lists started, not again on the rebuild")
        .containsExactly(EdgeState.NO_CRAWLER_IP_LISTS_WARNING);
  }

  /// A reload that replaces the IP lookup keeps the old one open for now, so a connection
  /// accepted just before the swap still gets its traits. The delayed close is tested in
  /// [#replacedIpLookupIsClosedAfterDelay(Path)].
  @Test
  void replacedIpLookupStaysOpenAfterReload(@TempDir Path dir) throws Exception {
    Path database = dir.resolve("ipinfo.mmdb");
    TinyMmdb.writeCountry(database, "DE");
    ProxyConfig withDatabase =
        CONFIG.toBuilder()
            .ipLookup(
                IpLookupConfig.builder()
                    .ipInfo(IpInfoConfig.builder().path(database.toString()).build())
                    .build())
            .build();
    InetAddress address = InetAddress.getByName("192.0.2.1");
    assertThat(reload(withDatabase)).isTrue();
    IpTraitsLookup first = steps.proxy.state().ipTraitsLookup();
    assertThat(first.lookup(address).isoCountry()).isEqualTo("DE");
    assertThat(reload(CONFIG)).isTrue();
    assertThat(steps.proxy.state().ipTraitsLookup()).isNotSameAs(first);
    assertThat(first.lookup(address).isoCountry())
        .as("the replaced lookup is not closed yet")
        .isEqualTo("DE");
  }

  /// A replaced IP lookup is closed after [EdgeState#REPLACED_IP_LOOKUP_CLOSE_DELAY_MILLIS], so its
  /// database readers are released. A lookup after the close finds its reader closed and is
  /// counted as an IP lookup error, so the trait stays unset.
  @Test
  void replacedIpLookupIsClosedAfterDelay(@TempDir Path dir) throws Exception {
    Path database = dir.resolve("ipinfo.mmdb");
    TinyMmdb.writeCountry(database, "DE");
    ProxyMetrics metrics = new ProxyMetrics();
    var lookup =
        CombinedIpTraitsLookup.create(
            IpLookupConfig.builder()
                .ipInfo(IpInfoConfig.builder().path(database.toString()).build())
                .build(),
            metrics,
            new ConfigFiles(),
            CombinedIpTraitsLookupTest.knownCrawlerIpLookup());
    InetAddress address = InetAddress.getByName("192.0.2.1");
    FakeTime time = new FakeTime();
    stateWithIpTraitsLookup(lookup)
        .closeReplacedBy(stateWithIpTraitsLookup(IpTraitsLookup.NONE), time.scheduler());
    time.advanceMillis(EdgeState.REPLACED_IP_LOOKUP_CLOSE_DELAY_MILLIS - 1);
    assertThat(lookup.lookup(address).isoCountry()).as("open until the delay").isEqualTo("DE");
    time.advanceMillis(1);
    assertThat(lookup.lookup(address).isoCountry()).as("closed after the delay").isNull();
    assertThat(metrics.ipLookupErrorCounter.collect().getDataPoints().getFirst().getValue())
        .isEqualTo(1);
  }

  /// A reload whose IP lookup cannot be closed logs it, so a reader left open is visible
  @Test
  void failedIpLookupCloseIsLogged() {
    EdgeState current = stateWithIpTraitsLookup(new FailingCloseLookup());
    EdgeState next = stateWithIpTraitsLookup(IpTraitsLookup.NONE);
    FakeTime time = new FakeTime();
    current.closeReplacedBy(next, time.scheduler());
    assertThat(logs.errors()).isEmpty();
    time.advanceMillis(EdgeState.REPLACED_IP_LOOKUP_CLOSE_DELAY_MILLIS);
    assertThat(logs.errors())
        .singleElement()
        .satisfies(
            e -> {
              assertThat(e.source()).isEqualTo(EdgeState.class.getName());
              assertThat(e.message()).isEqualTo("Closing IP lookup failed");
              assertThat(e.error()).hasMessage("close failed");
            });
  }

  @Test
  void restartOnlyChangeIsWarnedAndIgnored() {
    ProxyConfig otherPort =
        CONFIG.toBuilder().listen(CONFIG.listen().toBuilder().httpsPort(4711).build()).build();
    assertThat(reload(otherPort)).isTrue();
    assertThat(logs.messages(Proxy.class))
        .contains("Configuration change of 'listen.httpsPort' needs a restart, ignored");
  }

  /// The QUIC listener is bound at startup; switching it on by a reload warns and builds no QUIC
  /// contexts, the proxy started without them
  @Test
  void quicChangeIsWarnedAndIgnored() {
    ProxyConfig withQuic =
        CONFIG.toBuilder()
            .listen(
                CONFIG.listen().toBuilder().quic(QuicConfig.builder().enable(true).build()).build())
            .build();
    assertThat(reload(withQuic)).isTrue();
    assertThat(logs.messages(Proxy.class))
        .contains("Configuration change of 'listen.quic' needs a restart, ignored");
    assertThatThrownBy(() -> steps.proxy.state().ssl().mapQuic(null))
        .isInstanceOf(IllegalStateException.class);
  }

  /// The redirect port is read when the plain HTTP listener's pipeline is built, like the ports
  @Test
  void redirectHttpsPortChangeIsWarnedAndIgnored() {
    ProxyConfig otherPort =
        CONFIG.toBuilder()
            .listen(CONFIG.listen().toBuilder().redirectHttpsPort(443).build())
            .build();
    assertThat(reload(otherPort)).isTrue();
    assertThat(logs.messages(Proxy.class))
        .contains("Configuration change of 'listen.redirectHttpsPort' needs a restart, ignored");
  }

  /// The linger bounds are read when a connection's handlers are built, like the other keys of
  /// `listen.connection`: a changed bound needs a restart, the same bounds do not warn
  @Test
  void lingerBoundChangeIsWarnedAndIgnored() {
    ProxyConfig defaults = withConnection(ConnectionConfig.DEFAULT);
    steps.finish_and_check_for_leaks();
    steps = new CompleteTest.Steps().given_initialized_proxy_with(defaults);
    assertThat(reload(withConnection(ConnectionConfig.DEFAULT.toBuilder().build()))).isTrue();
    assertThat(logs.messages(Proxy.class)).noneMatch(m -> m.contains("needs a restart"));
    assertThat(
            reload(
                withConnection(
                    ConnectionConfig.DEFAULT.toBuilder().lingerTotalSeconds(60).build())))
        .isTrue();
    assertThat(logs.messages(Proxy.class))
        .contains("Configuration change of 'listen.connection' needs a restart, ignored");
  }

  private static ProxyConfig withConnection(ConnectionConfig connection) {
    return CONFIG.toBuilder()
        .listen(CONFIG.listen().toBuilder().connection(connection).build())
        .build();
  }

  @Test
  void changesAreLoggedAsDiff() {
    reload(CONFIG.toBuilder().sites(sites("a.com", response("B"))).build());
    assertThat(logs.messages(Proxy.class))
        .anyMatch(
            m ->
                m.startsWith("Configuration reloaded, changes:")
                    && m.contains("-       text: A")
                    && m.contains("+       text: B"));
    logs.clear();
    reload(CONFIG.toBuilder().sites(sites("a.com", response("B"))).build());
    assertThat(logs.messages(Proxy.class)).contains("Configuration reloaded, no changes");
  }

  @Test
  void sniCertificatesReloaded() {
    var defaultContext = steps.proxy.state().ssl().map("other.com");
    ProxyConfig withSni =
        CONFIG.toBuilder()
            .listen(
                CONFIG.listen().toBuilder()
                    .snis(List.of(SniConfig.builder().host("other.com").ssl(OTHER_SSL).build()))
                    .build())
            .build();
    assertThat(reload(withSni)).isTrue();
    var sniContext = steps.proxy.state().ssl().map("other.com");
    assertThat(sniContext).isNotNull().isNotSameAs(defaultContext);
    assertThat(logs.messages(Proxy.class))
        .anyMatch(
            m ->
                m.startsWith("Certificates reloaded, changes:")
                    && m.contains("added other.com: subject=")
                    && m.contains("notAfter=")
                    && !m.contains("default_host:"));
    logs.clear();
    reload(withSni);
    assertThat(logs.messages(Proxy.class))
        .contains("Configuration reloaded, no changes")
        .noneMatch(m -> m.startsWith("Certificates reloaded"));
    assertThat(steps.proxy.state().ssl().map("other.com"))
        .as("an unchanged certificate keeps its context")
        .isSameAs(sniContext);
  }

  /// A renewed certificate whose key is not written yet: the reload is rejected, TLS goes on
  /// with the active context. The other key is a fixture: generating an RSA key took about
  /// 0.65 s of this test (sequential run, 2026-11-28).
  @Test
  void keyOfAnotherCertificateKeepsActiveContext() {
    var activeContext = steps.proxy.state().ssl().map("a.com");
    String key = "classpath:ssl/other.key";
    ProxyConfig mismatched =
        CONFIG.toBuilder()
            .listen(
                CONFIG.listen().toBuilder().ssl(TEST_SSL.toBuilder().keyPath(key).build()).build())
            .build();
    assertThat(reload(mismatched)).isFalse();
    assertThat(logs.errors())
        .extracting(LogCapture.Entry::message)
        .singleElement(STRING)
        .startsWith("Configuration rejected")
        .contains(key);
    assertThat(steps.proxy.state().ssl().map("a.com")).isSameAs(activeContext);
    steps.when_requesting("a.com", "/").then_expect_content("A");
  }

  /// The files the active configuration read are reported for the [ConfigFileWatcher]
  @Test
  void referencedFilesAreTheFilesTheConfigurationRead(@TempDir Path dir) throws IOException {
    assertThat(steps.proxy.referencedFiles()).as("only class path resources").isEmpty();
    Path key = copyResource("ssl/test.key", dir);
    Path cert = copyResource("ssl/test.crt", dir);
    Path page = Files.writeString(dir.resolve("page.html"), "page");
    Path token = Files.writeString(dir.resolve("token"), "secret\n");
    ProxyConfig withFiles =
        CONFIG.toBuilder()
            .listen(
                CONFIG.listen().toBuilder()
                    .ssl(
                        SslConfig.builder()
                            .keyPath(key.toString())
                            .certPath(cert.toString())
                            .build())
                    .build())
            .protection(deflectorWithSecret(SecretConfig.builder().file(token.toString()).build()))
            .sites(
                sites(
                    "a.com",
                    SiteConfig.builder()
                        .response(ResponseConfig.builder().file(page.toString()).build())
                        .build()))
            .build();
    assertThat(reload(withFiles)).isTrue();
    assertThat(steps.proxy.referencedFiles())
        .containsOnlyKeys(
            key.toAbsolutePath(),
            cert.toAbsolutePath(),
            page.toAbsolutePath(),
            token.toAbsolutePath());
    assertThat(steps.proxy.reload(withFiles.toBuilder().listen(null).build()).applied()).isFalse();
    assertThat(steps.proxy.referencedFiles()).as("a rejected reload keeps them").hasSize(4);
  }

  /// The files a rejected configuration tried to read, a missing one too, are reported as well,
  /// so the watcher retries when the file is fixed; an applied reload drops them
  @Test
  void filesOfARejectedConfigurationAreReported(@TempDir Path dir) throws IOException {
    Path token = dir.resolve("token");
    ProxyConfig withSecret =
        CONFIG.toBuilder()
            .protection(deflectorWithSecret(SecretConfig.builder().file(token.toString()).build()))
            .build();
    assertThat(reload(withSecret)).isFalse();
    assertThat(steps.proxy.referencedFiles())
        .containsOnly(Map.entry(token.toAbsolutePath(), ConfigFiles.Fingerprint.ABSENT));
    Files.writeString(token, "secret");
    assertThat(reload(withSecret)).isTrue();
    assertThat(steps.proxy.referencedFiles().get(token.toAbsolutePath()))
        .isEqualTo(ConfigFiles.Fingerprint.of(token));
    assertThat(reload(CONFIG)).isTrue();
    assertThat(steps.proxy.referencedFiles()).isEmpty();
  }

  /// Deflector protection with the given admission secret
  static ProtectionConfig deflectorWithSecret(SecretConfig secret) {
    return ProtectionConfig.builder()
        .deflector(
            DeflectorConfig.builder()
                .serverIpv4Address("127.0.0.1")
                .tokenGenerators(
                    List.of(
                        AdmissionTokenGeneratorConfig.builder().prefix("X").secret(secret).build()))
                .build())
        .build();
  }

  /// Read the field from the next request so the check covers the active pipeline after reload.
  private String loggedConfigId() throws IOException {
    int index = steps.requestLog.lines().size();
    steps.when_requesting("a.com", "/");
    String id =
        new ObjectMapper()
            .readTree(steps.requestLog.lines().get(index))
            .required(SensepitchLogFields.CONFIG_ID)
            .asText();
    assertThat(id).matches("[0-9a-f]{16}");
    return id;
  }

  @Test
  void loggedConfigIdIgnoresInlineSecretChanges() throws IOException {
    ProtectionConfig first = deflectorWithSecret(SecretConfig.builder().value("first").build());
    ProtectionConfig second = deflectorWithSecret(SecretConfig.builder().value("second").build());
    assertThat(reload(CONFIG.toBuilder().protection(first).build())).isTrue();
    String id = loggedConfigId();
    assertThat(reload(CONFIG.toBuilder().protection(second).build())).isTrue();
    assertThat(loggedConfigId()).isEqualTo(id);
  }

  @Test
  void loggedConfigIdIgnoresFileRotation(@TempDir Path dir) throws IOException {
    Path token = Files.writeString(dir.resolve("token"), "one");
    ProxyConfig config =
        CONFIG.toBuilder()
            .protection(deflectorWithSecret(SecretConfig.builder().file(token.toString()).build()))
            .build();
    assertThat(reload(config)).isTrue();
    String first = loggedConfigId();
    Files.writeString(token, "replacement");
    assertThat(reload(config)).isTrue();
    assertThat(loggedConfigId()).isEqualTo(first);
    assertThat(reload(config.toBuilder().sites(sites("a.com", response("changed"))).build()))
        .isTrue();
    assertThat(loggedConfigId()).isNotEqualTo(first);
  }

  /// Two states that differ only in their IP lookup, for the close-replaced tests. The other
  /// fields are irrelevant to [EdgeState#closeReplacedBy].
  private static EdgeState stateWithIpTraitsLookup(IpTraitsLookup lookup) {
    return new EdgeState(
        CONFIG,
        null,
        null,
        null,
        null,
        lookup,
        null,
        new UpstreamRegistry((name, config) -> null, null),
        null,
        Set.of());
  }

  /// An IP lookup whose close fails, for the close-replaced error path
  private static final class FailingCloseLookup implements IpTraitsLookup, AutoCloseable {
    @Override
    public IpTraits lookup(InetAddress address) {
      return IpTraits.builder().build();
    }

    @Override
    public void close() throws Exception {
      throw new IOException("close failed");
    }
  }

  static Path copyResource(String resource, Path dir) throws IOException {
    Path target = dir.resolve(Path.of(resource).getFileName());
    try (InputStream in = ConfigReloadTest.class.getResourceAsStream("/" + resource)) {
      Files.copy(in, target);
    }
    return target;
  }

  /// A known host without its Let's Encrypt files neither fails the startup nor the reload: it
  /// gets the default certificate and is counted, until the watcher applies its files. They come
  /// as a directory renamed into place, like the files of a Kubernetes Secret volume.
  @Test
  void knownHostWithoutCertificateIsServedWhenItsFilesAppear(@TempDir Path dir) throws Exception {
    Path live = Files.createDirectory(dir.resolve("live"));
    // the site's host has its files
    Path site = Files.createDirectory(live.resolve("a.com"));
    copyResource("letsencrypt/live/example.org/fullchain.pem", site);
    copyResource("letsencrypt/live/example.org/privkey.pem", site);
    ProxyConfig withHost =
        CONFIG.toBuilder()
            .listen(
                CONFIG.listen().toBuilder()
                    .letsEncrypt(true)
                    .letsEncryptPrefix(live + "/")
                    .hosts(List.of("b.org"))
                    .build())
            .build();
    Proxy started = new Proxy(withHost, new RequestLogCapture());
    assertThat(SslSetupTest.hostsWithoutCertificate(started.metricsRegistry())).isEqualTo(1);
    assertThat(logs.messages(SslSetup.class))
        .singleElement(STRING)
        .startsWith("No certificate for known host b.org");
    started.shutdown();
    assertThat(SslSetupTest.hostsWithoutCertificate(steps.proxy.metricsRegistry())).isZero();
    assertThat(reload(withHost)).isTrue();
    SslSetup without = steps.proxy.state().ssl();
    assertThat(without.map("b.org")).isSameAs(without.map(null));
    assertThat(SslSetupTest.hostsWithoutCertificate(steps.proxy.metricsRegistry())).isEqualTo(1);
    BlockingQueue<ReloadResult> results = new LinkedBlockingQueue<>();
    try (ConfigFileWatcher ignored = startWatcher(dir, withHost, results)) {
      Path staged = Files.createDirectory(dir.resolve("b.org.tmp"));
      copyResource("letsencrypt/live/example.org/fullchain.pem", staged);
      copyResource("letsencrypt/live/example.org/privkey.pem", staged);
      Files.move(staged, live.resolve("b.org"), StandardCopyOption.ATOMIC_MOVE);
      assertThat(results.poll(EVENT_TIMEOUT.toNanos(), NANOSECONDS))
          .isEqualTo(ReloadResult.APPLIED);
    }
    SslSetup with = steps.proxy.state().ssl();
    assertThat(with.map("b.org")).isNotSameAs(with.map(null));
    assertThat(with.hostsWithoutCertificate()).isEmpty();
    assertThat(SslSetupTest.hostsWithoutCertificate(steps.proxy.metricsRegistry())).isZero();
  }

  /// The configuration is logged first, before what is built from it
  @Test
  void certificatesLoggedAtStartup() {
    logs.clear();
    new Proxy(CONFIG, new RequestLogCapture());
    assertThat(logs.messages(Proxy.class)).first(STRING).startsWith("Configuration:\n");
    assertThat(logs.messages(Proxy.class))
        .anyMatch(
            m ->
                m.startsWith("Certificates loaded:")
                    && m.contains("default_host: subject=")
                    && m.contains("file=classpath:ssl/test.crt"));
  }
}
