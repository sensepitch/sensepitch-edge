package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
/// copy missing after a failed download fails the start, except the crawler release in the
/// default directory of the host. The downloads themselves, at the start, on a reload and as
/// refreshes, are tested in `ScratchDownloadsTest` against a server on loopback.
///
/// Nothing here reaches the network: either the copies are in place, or the download fails before
/// its first request, because the scratch directory cannot be written; that needs a user file
/// permissions apply to, not root, as in `ProxyEnvironmentTest`. The proxies
/// schedule refreshes, a missing copy after the first retry delay, at least 30 seconds, one in
/// place after a random delay of up to an hour; the test closes the proxy before.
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

  /// A failed download is logged by the downloader; the configuration then finds no lists in the
  /// configured scratch directory and the edge does not start
  @Test
  void failedDownloadFailsTheStart() throws Exception {
    makeScratchReadOnly();
    assertThatThrownBy(
            () ->
                new Proxy(
                    config(false), new RequestLogCapture(), ScratchDirectoryConfigTest.NO_DEFAULT))
        .hasMessageContaining(KnownCrawlersDownload.DIRECTORY);
    assertThat(logs.messages(ScratchDownloads.class))
        .containsExactly("Download of known_crawlers failed: java.nio.file.AccessDeniedException");
  }

  /// In the default scratch directory of the host the release may be missing: a failed download
  /// starts the edge without the lists, with a warning; once the zips are in place, a reload, as
  /// the watcher runs it after the rename, reads them
  @Test
  void defaultDirectoryStartsWithoutTheRelease() throws Exception {
    makeScratchReadOnly();
    ProxyEnvironment host = new ProxyEnvironment(1, scratch.toString());
    proxy = new Proxy(config(false), new RequestLogCapture(), host);
    assertThat(proxy.state().ipTraitsLookup().lookup(CRAWLER).crawler()).isNull();
    assertThat(logs.messages(EdgeState.class))
        .contains(EdgeState.CRAWLER_LISTS_NOT_DOWNLOADED_WARNING);

    makeScratchWritable();
    placeRelease();
    assertThat(proxy.reload(config(false)).applied()).isTrue();
    assertThat(proxy.state().ipTraitsLookup().lookup(CRAWLER).crawler()).isNotNull();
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
