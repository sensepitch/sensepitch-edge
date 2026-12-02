package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

/// The scratch directory in the [Proxy]: the copies in it are read like configured files, and a
/// missing copy leaves the edge serving without it and not ready, until it arrives. The downloads
/// themselves, at the start, on a reload and as refreshes, are tested in `ScratchDownloadsTest`
/// against a server on loopback.
///
/// Nothing here reaches the network: either the copies are in place, or the download, which a
/// missing copy starts at once in the background, fails before its first request, because the
/// scratch directory cannot be written; that needs a user file permissions apply to, not root, as
/// in `ProxyEnvironmentTest`. The test waits for that failure before it makes the directory
/// writable. The retry comes after at least 30 seconds, a refresh of a copy in place after a
/// random delay of up to an hour; the test closes the proxy before.
///
/// @author Jens Wilke
class ScratchDirectoryProxyTest {

  static final String TOKEN = "proxy-token";

  /// An address of a tier 1 list of the release fixture
  static final InetAddress CRAWLER = InetAddress.ofLiteral("192.0.2.64");

  /// In the first quarter of the test database, see [TinyMmdb]
  static final InetAddress BELGIAN = InetAddress.ofLiteral("10.0.0.1");

  static byte[] database;

  @TempDir static Path fixtures;

  @TempDir Path scratch;

  @RegisterExtension LogCapture logs = new LogCapture();

  Proxy proxy;

  @BeforeAll
  static void writeDatabase() throws IOException {
    Path file = fixtures.resolve("ipinfo.mmdb");
    TinyMmdb.writeIpInfoQuarters(
        file, Arrays.asList(Map.of("country_code", "BE", "asn", "AS1"), null, null, null));
    database = Files.readAllBytes(file);
  }

  @AfterEach
  void stop() throws IOException {
    if (proxy != null) {
      proxy.shutdown();
    }
    makeScratchWritable();
  }

  /// The copies in the scratch directory are used, a restart needs no network; the IP lookup
  /// reads them and the watcher is told about them
  @Test
  void startReadsTheCopies() throws Exception {
    placeRelease();
    Files.write(IpInfoDownload.file(scratch), database);
    proxy = new Proxy(config(true), new RequestLogCapture(), ScratchDirectoryConfigTest.NO_DEFAULT);
    assertThat(proxy.state().ipTraitsLookup().lookup(CRAWLER).crawler()).isNotNull();
    assertThat(proxy.state().ipTraitsLookup().lookup(BELGIAN).isoCountry()).isEqualTo("BE");
    assertThat(proxy.referencedFiles())
        .containsKeys(
            KnownCrawlersDownload.directory(scratch).toAbsolutePath().resolve("*.zip"),
            IpInfoDownload.file(scratch).toAbsolutePath());
  }

  /// Missing copies do not delay the start: the edge starts without the data, warns per source
  /// that it downloads it, and is not ready. The downloads run in the background and fail here.
  /// Once the copies arrive, the downloader tells the proxy, which reloads its active
  /// configuration, also without a watcher, and is ready.
  @Test
  void missingCopiesStartNotReady() throws Exception {
    makeScratchReadOnly();
    proxy = new Proxy(config(true), new RequestLogCapture(), ScratchDirectoryConfigTest.NO_DEFAULT);
    assertThat(logs.messages(ScratchDownloads.class))
        .filteredOn(message -> message.startsWith(ScratchDownloads.COPY_MISSING))
        .hasSize(2);
    assertThat(proxy.missingDownloads())
        .containsExactlyInAnyOrder(KnownCrawlersDownload.SOURCE, IpInfoDownload.SOURCE);
    assertThat(proxy.state().ipTraitsLookup().lookup(CRAWLER).crawler()).isNull();
    assertThat(proxy.state().ipTraitsLookup().lookup(BELGIAN).isoCountry()).isNull();
    assertThat(proxy.referencedFiles()).containsKey(IpInfoDownload.file(scratch).toAbsolutePath());
    // before the scratch directory is writable, so the first attempts never reach the network;
    // the retries come after a minute at the earliest, after the test
    TestingParameters.await(
        "both downloads failed",
        () -> failures(KnownCrawlersDownload.SOURCE) >= 1 && failures(IpInfoDownload.SOURCE) >= 1);

    makeScratchWritable();
    placeRelease();
    Files.write(IpInfoDownload.file(scratch), database);
    String configId = proxy.state().configId();
    proxy.downloadArrived(sourceNamed(IpInfoDownload.SOURCE));
    assertThat(proxy.missingDownloads()).isEmpty();
    assertThat(proxy.state().configId()).isEqualTo(configId);
    assertThat(proxy.state().ipTraitsLookup().lookup(CRAWLER).crawler()).isNotNull();
    assertThat(proxy.state().ipTraitsLookup().lookup(BELGIAN).isoCountry()).isEqualTo("BE");

    // a copy the active state already has needs no reload
    EdgeState complete = proxy.state();
    proxy.downloadArrived(sourceNamed(KnownCrawlersDownload.SOURCE));
    assertThat(proxy.state()).isSameAs(complete);
  }

  /// The failed downloads of a source, counted on the download thread
  private double failures(String source) {
    return new ScrapedMetrics(proxy.metricsRegistry().scrape())
        .counter(ScratchDownloads.FAILURES_METRIC, ScratchDownloads.SOURCE_LABEL, source)
        .getValue();
  }

  /// The source of the test configuration with the name
  private DownloadSource sourceNamed(String name) {
    return new ScratchDownloads(null, null, null, null, null)
        .sources(config(true), new ConfigFiles()).stream()
            .filter(source -> source.name().equals(name))
            .findFirst()
            .orElseThrow();
  }

  /// A token added by a reload with the database in place applies, the lookup reads it
  @Test
  void reloadAddingTheTokenReadsTheDatabase() throws Exception {
    placeRelease();
    Files.write(IpInfoDownload.file(scratch), database);
    proxy =
        new Proxy(config(false), new RequestLogCapture(), ScratchDirectoryConfigTest.NO_DEFAULT);
    assertThat(proxy.state().ipTraitsLookup().lookup(BELGIAN).isoCountry()).isNull();
    assertThat(proxy.reload(config(true)).applied()).isTrue();
    assertThat(proxy.state().ipTraitsLookup().lookup(BELGIAN).isoCountry()).isEqualTo("BE");
  }

  private ProxyConfig config(boolean withToken) {
    ProxyConfig.Builder builder =
        ConfigReloadTest.CONFIG.toBuilder()
            .process(ScratchDirectoryConfigTest.scratch(scratch.toString()));
    if (withToken) {
      builder.ipLookup(
          IpLookupConfig.builder()
              .ipInfo(
                  IpInfoConfig.builder().token(SecretConfig.builder().value(TOKEN).build()).build())
              .build());
    }
    return builder.build();
  }

  /// The release fixture in the scratch directory, as a download leaves it
  private void placeRelease() throws IOException {
    Path release = ReleasedListsKnownCrawlerIpLookupTest.fixtureDirectory();
    Path directory = Files.createDirectories(KnownCrawlersDownload.directory(scratch));
    for (String tier : KnownCrawlersDownload.TIERS) {
      String zip = KnownCrawlersDownload.FILE_PREFIX + tier + ".zip";
      Files.copy(release.resolve(zip), directory.resolve(zip));
    }
  }

  /// A scratch directory that cannot be written, so a download fails before its first request,
  /// at `Files.createDirectories`
  private void makeScratchReadOnly() throws IOException {
    Files.setPosixFilePermissions(scratch, PosixFilePermissions.fromString("r-xr-xr-x"));
  }

  /// Undoes [#makeScratchReadOnly()], also so the temporary directory can be deleted
  private void makeScratchWritable() throws IOException {
    Files.setPosixFilePermissions(scratch, PosixFilePermissions.fromString("rwxr-xr-x"));
  }
}
