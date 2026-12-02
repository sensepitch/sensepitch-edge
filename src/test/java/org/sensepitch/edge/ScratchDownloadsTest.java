package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.sensepitch.edge.ScratchDownloads.REFRESH_INTERVAL_MILLIS;
import static org.sensepitch.edge.ScratchDownloads.REFRESH_JITTER_MILLIS;
import static org.sensepitch.edge.ScratchDownloads.RETRY_INITIAL_MILLIS;

import io.netty.handler.codec.DateFormatter;
import io.prometheus.metrics.model.registry.PrometheusRegistry;
import io.prometheus.metrics.model.snapshots.CounterSnapshot;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Stream;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

/// The downloads into the scratch directory against [FakeDownloadServer] on loopback, on the
/// simulated clock of [FakeTime]: the refreshes run on the test thread when the test moves the
/// clock, so no test waits real time. The jitter is always the largest, so the delays are the
/// bounds of the design: the first refresh after [ScratchDownloads#REFRESH_JITTER_MILLIS], then
/// every interval plus that jitter, the retries after 60, 120 and 240 seconds. The integration
/// into the start and the reload is tested in `ScratchDirectoryProxyTest`, the configuration in
/// `ScratchDirectoryConfigTest`.
///
/// @author Jens Wilke
class ScratchDownloadsTest {

  /// The largest value, see the class doc
  static final RandomNumberProvider LARGEST = bound -> bound - 1;

  static final String RELEASED = "Tue, 01 Dec 2026 19:00:00 GMT";

  static final String TOKEN = "secret-token";

  static final List<String> TIERS = KnownCrawlersDownload.TIERS;

  /// The release fixture, the bytes of each tier zip
  static Map<String, byte[]> zipsByTier;

  /// Two IPinfo databases with different content
  static byte[] database;

  static byte[] newerDatabase;

  @TempDir static Path fixtures;

  @TempDir Path scratch;

  @RegisterExtension LogCapture logs = new LogCapture();

  FakeDownloadServer server;
  FakeTime time = new FakeTime();
  ScratchDownloads downloads;
  KnownCrawlersDownload crawlers;
  IpInfoDownload ipInfo;

  @BeforeAll
  static void readFixtures() throws IOException {
    Path release = ReleasedListsKnownCrawlerIpLookupTest.fixtureDirectory();
    zipsByTier = new HashMap<>();
    for (String tier : TIERS) {
      zipsByTier.put(
          tier,
          Files.readAllBytes(release.resolve(KnownCrawlersDownload.FILE_PREFIX + tier + ".zip")));
    }
    database = writeDatabase("BE");
    newerDatabase = writeDatabase("NL");
  }

  private static byte[] writeDatabase(String country) throws IOException {
    Path file = fixtures.resolve(country + ".mmdb");
    TinyMmdb.writeIpInfoQuarters(
        file, Arrays.asList(Map.of("country_code", country, "asn", "AS1"), null, null, null));
    return Files.readAllBytes(file);
  }

  @BeforeEach
  void start() throws IOException {
    server = new FakeDownloadServer();
    downloads = new ScratchDownloads(time.scheduler(), LARGEST, TestingParameters.EVENT_TIMEOUT);
    crawlers =
        new KnownCrawlersDownload(
            KnownCrawlersDownload.directory(scratch), server.knownCrawlersUri());
    ipInfo = new IpInfoDownload(IpInfoDownload.file(scratch), TOKEN, server.ipInfoUri());
  }

  @AfterEach
  void stop() {
    downloads.close();
    server.close();
  }

  // the crawler release

  /// At the start the tiers are downloaded, carry the release time and are read as the release
  @Test
  void missingReleaseIsDownloaded() throws IOException {
    serveRelease(FakeDownloadServer.Reply::ok);
    downloads.downloadMissing(List.of(crawlers));
    for (String tier : TIERS) {
      Path zip = zip(tier);
      assertThat(zip).hasBinaryContent(zipsByTier.get(tier));
      assertThat(Files.getLastModifiedTime(zip).toMillis())
          .isEqualTo(DateFormatter.parseHttpDate(RELEASED).getTime());
    }
    assertThat(server.requests())
        .extracting(FakeDownloadServer.Request::ifModifiedSince)
        .containsOnlyNulls()
        .hasSize(TIERS.size());
    assertThat(filesIn(crawlers.directory())).hasSize(TIERS.size());
    assertThat(
            ReleasedListsKnownCrawlerIpLookup.read(crawlers.directory(), new ConfigFiles())
                .allMatches(InetAddress.ofLiteral("192.0.2.64")))
        .isNotEmpty();
  }

  /// A copy in place is used, a restart needs no network
  @Test
  void presentReleaseIsNotDownloadedAtTheStart() {
    serveRelease(FakeDownloadServer.Reply::ok);
    downloads.downloadMissing(List.of(crawlers));
    server.requests().clear();
    downloads.downloadMissing(List.of(crawlers));
    assertThat(server.requests()).isEmpty();
  }

  /// The refresh asks with the release time of the copy; a `304` keeps it, the next refresh
  /// follows after the interval plus the jitter
  @Test
  void refreshIsConditionalAndRegular() {
    serveRelease(FakeDownloadServer.Reply::ok);
    downloads.downloadMissing(List.of(crawlers));
    serveRelease(_ -> FakeDownloadServer.Reply.status(304));
    server.requests().clear();
    downloads.refreshPeriodically(List.of(crawlers));

    time.advanceMillis(REFRESH_JITTER_MILLIS - 1);
    assertThat(server.requests()).isEmpty();
    time.advanceMillis(1);
    assertThat(server.requests())
        .extracting(FakeDownloadServer.Request::ifModifiedSince)
        .containsExactly(RELEASED, RELEASED, RELEASED);
    assertThat(zip("tier1")).hasBinaryContent(zipsByTier.get("tier1"));

    server.requests().clear();
    time.advanceMillis(REFRESH_INTERVAL_MILLIS + REFRESH_JITTER_MILLIS - 1);
    assertThat(server.requests()).isEmpty();
    time.advanceMillis(1);
    assertThat(server.requests()).hasSize(TIERS.size());
    assertThat(failures(KnownCrawlersDownload.SOURCE)).isZero();
  }

  /// A new release replaces the copy; without `Last-Modified` the file keeps the time of the
  /// download
  @Test
  void newReleaseReplacesTheCopy() throws IOException {
    serveRelease(FakeDownloadServer.Reply::ok);
    downloads.downloadMissing(List.of(crawlers));
    server.crawlerZip("tier1", FakeDownloadServer.Reply.ok(zipsByTier.get("tier2")));
    downloads.refreshPeriodically(List.of(crawlers));
    time.advanceMillis(REFRESH_JITTER_MILLIS);
    assertThat(zip("tier1")).hasBinaryContent(zipsByTier.get("tier2"));
    assertThat(Files.getLastModifiedTime(zip("tier1")).toMillis())
        .isGreaterThan(DateFormatter.parseHttpDate(RELEASED).getTime());
    assertThat(filesIn(crawlers.directory())).hasSize(TIERS.size());
  }

  /// A failed download at the start is counted and logged with the status; the tier downloaded
  /// before is not renamed into place, a release is complete or not there, and the tiers after
  /// are not asked for. Whether the start goes on is decided where the configuration reads the
  /// copy, see `ScratchDirectoryProxyTest`.
  @Test
  void failedDownloadAtTheStartIsCounted() throws IOException {
    serveRelease(FakeDownloadServer.Reply::ok);
    server.crawlerZip("tier2", FakeDownloadServer.Reply.status(503));
    downloads.downloadMissing(List.of(crawlers));
    assertThat(filesIn(crawlers.directory())).isEmpty();
    assertThat(server.requests()).hasSize(2);
    assertThat(failures(KnownCrawlersDownload.SOURCE)).isOne();
    assertThat(logs.messages(ScratchDownloads.class))
        .containsExactly(
            "Download of known_crawlers failed: sensepitch-known-crawlers-tier2.zip: HTTP status"
                + " 503");
  }

  /// A downloaded zip the reader refuses is not renamed into place, the copy stays
  /// A refresh whose new tier 1 arrived but whose tier 2 failed keeps the old tier 1: the
  /// directory never holds tiers of two releases
  @Test
  void failedRefreshKeepsTheWholeRelease() throws IOException {
    serveRelease(FakeDownloadServer.Reply::ok);
    downloads.downloadMissing(List.of(crawlers));
    server.crawlerZip("tier1", FakeDownloadServer.Reply.ok(zipsByTier.get("tier3")));
    server.crawlerZip("tier2", FakeDownloadServer.Reply.status(503));
    downloads.refreshPeriodically(List.of(crawlers));
    time.advanceMillis(REFRESH_JITTER_MILLIS);
    assertThat(failures(KnownCrawlersDownload.SOURCE)).isOne();
    assertThat(zip("tier1")).hasBinaryContent(zipsByTier.get("tier1"));
    assertThat(filesIn(crawlers.directory())).hasSize(TIERS.size());
  }

  @Test
  void brokenZipIsRejected() throws IOException {
    serveRelease(FakeDownloadServer.Reply::ok);
    downloads.downloadMissing(List.of(crawlers));
    server.crawlerZip("tier1", FakeDownloadServer.Reply.ok("not a zip".getBytes()));
    downloads.refreshPeriodically(List.of(crawlers));
    time.advanceMillis(REFRESH_JITTER_MILLIS);
    assertThat(zip("tier1")).hasBinaryContent(zipsByTier.get("tier1"));
    assertThat(filesIn(crawlers.directory())).hasSize(TIERS.size());
    assertThat(failures(KnownCrawlersDownload.SOURCE)).isOne();
    assertThat(logs.messages(ScratchDownloads.class))
        .singleElement(InstanceOfAssertFactories.STRING)
        .startsWith(
            "Download of known_crawlers failed: sensepitch-known-crawlers-tier1.zip rejected:");
  }

  /// After a failure three retries with a growing backoff, then the regular interval
  @Test
  void failedRefreshIsRetriedThreeTimes() {
    serveRelease(FakeDownloadServer.Reply::ok);
    downloads.downloadMissing(List.of(crawlers));
    serveRelease(_ -> FakeDownloadServer.Reply.status(500));
    server.requests().clear();
    downloads.refreshPeriodically(List.of(crawlers));
    time.advanceMillis(REFRESH_JITTER_MILLIS);
    assertThat(server.requests()).hasSize(1);
    for (int retry = 0; retry < ScratchDownloads.MAX_RETRIES; retry++) {
      long backoff = RETRY_INITIAL_MILLIS << retry;
      time.advanceMillis(backoff - 1);
      assertThat(server.requests()).as("before retry %d", retry).hasSize(1 + retry);
      time.advanceMillis(1);
      assertThat(server.requests()).as("retry %d", retry).hasSize(2 + retry);
    }
    time.advanceMillis(REFRESH_INTERVAL_MILLIS + REFRESH_JITTER_MILLIS - 1);
    assertThat(server.requests()).hasSize(1 + ScratchDownloads.MAX_RETRIES);
    time.advanceMillis(1);
    assertThat(server.requests()).hasSize(2 + ScratchDownloads.MAX_RETRIES);
    assertThat(failures(KnownCrawlersDownload.SOURCE)).isEqualTo(2 + ScratchDownloads.MAX_RETRIES);
  }

  /// A source whose first download failed, without a copy, is refreshed after the first retry
  /// delay, not after the jitter
  @Test
  void missingReleaseIsRetriedSoon() {
    downloads.downloadMissing(List.of(crawlers));
    assertThat(failures(KnownCrawlersDownload.SOURCE)).isOne();
    serveRelease(FakeDownloadServer.Reply::ok);
    downloads.refreshPeriodically(List.of(crawlers));
    time.advanceMillis(RETRY_INITIAL_MILLIS - 1);
    assertThat(crawlers.present()).isFalse();
    time.advanceMillis(1);
    assertThat(crawlers.present()).isTrue();
  }

  /// An equal source of a reload keeps its schedule, a removed one is cancelled, close stops all
  @Test
  void reloadKeepsAnEqualSourceAndCancelsARemovedOne() throws IOException {
    serveRelease(FakeDownloadServer.Reply::ok);
    downloads.downloadMissing(List.of(crawlers));
    Files.write(ipInfo.file(), database);
    server.requests().clear();
    serveRelease(_ -> FakeDownloadServer.Reply.status(304));
    downloads.refreshPeriodically(List.of(crawlers, ipInfo));
    time.advanceMillis(REFRESH_JITTER_MILLIS - 1);
    downloads.refreshPeriodically(
        List.of(new KnownCrawlersDownload(crawlers.directory(), crawlers.baseUri())));
    time.advanceMillis(1);
    assertThat(server.requests()).hasSize(TIERS.size());
    downloads.close();
    time.advanceMillis(REFRESH_INTERVAL_MILLIS + REFRESH_JITTER_MILLIS);
    assertThat(server.requests()).hasSize(TIERS.size());
  }

  /// A failure that is no [DownloadException] is logged with its class only
  @Test
  void otherFailureIsLoggedWithItsClass() throws IOException {
    Files.writeString(crawlers.directory(), "a file, no directory");
    downloads.downloadMissing(List.of(crawlers));
    assertThat(logs.messages(ScratchDownloads.class))
        .containsExactly(
            "Download of known_crawlers failed: java.nio.file.FileAlreadyExistsException");
  }

  /// A source that cannot be reached
  @Test
  void connectionFailureIsLoggedWithItsClass() {
    KnownCrawlersDownload unreachable;
    try (FakeDownloadServer closed = new FakeDownloadServer()) {
      unreachable = new KnownCrawlersDownload(crawlers.directory(), closed.knownCrawlersUri());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    downloads.downloadMissing(List.of(unreachable));
    assertThat(logs.messages(ScratchDownloads.class))
        .containsExactly("Download of known_crawlers failed: java.net.ConnectException");
  }

  /// An interrupt, e.g. of the starting thread, ends the downloads, keeps the interrupt status
  /// and counts nothing
  @Test
  void interruptEndsTheDownloadsAtTheStart() {
    Thread.currentThread().interrupt();
    downloads.downloadMissing(List.of(crawlers, ipInfo));
    assertThat(Thread.interrupted()).isTrue();
    assertThat(failures(KnownCrawlersDownload.SOURCE)).isZero();
    assertThat(failures(IpInfoDownload.SOURCE)).isZero();
  }

  /// Close interrupts a download in progress on the download thread: the thread ends while the
  /// server still holds the body, nothing is counted
  @Test
  void closeInterruptsTheRunningDownload() throws Exception {
    serveRelease(FakeDownloadServer.Reply::ok);
    downloads.downloadMissing(List.of(crawlers));
    CountDownLatch body = new CountDownLatch(1);
    // one byte: released after the test, the body is written at once, whether or not the
    // cancelled client still reads, so stopping the server does not wait for it
    server.crawlerZip("tier1", FakeDownloadServer.Reply.ok(new byte[] {1}).holdBodyOn(body));
    server.requests().clear();
    ScheduledExecutorService thread = Executors.newSingleThreadScheduledExecutor();
    ScratchDownloads running = new ScratchDownloads(thread, _ -> 0, TestingParameters.OUT_OF_REACH);
    try {
      running.refreshPeriodically(List.of(crawlers));
      server.awaitRequest();
      running.close();
      assertThat(thread.awaitTermination(TestingParameters.EVENT_TIMEOUT_SECONDS, TimeUnit.SECONDS))
          .isTrue();
      assertThat(failures(running, KnownCrawlersDownload.SOURCE)).isZero();
      assertThat(zip("tier1")).hasBinaryContent(zipsByTier.get("tier1"));
    } finally {
      body.countDown();
    }
  }

  // the IPinfo database

  /// At the start the database is downloaded through the redirect, without a checksum request
  @Test
  void missingDatabaseIsDownloaded() {
    server.ipInfoDatabase(TOKEN, database);
    downloads.downloadMissing(List.of(ipInfo));
    assertThat(ipInfo.file()).hasBinaryContent(database);
    assertThat(server.requests())
        .extracting(FakeDownloadServer.Request::path)
        .containsExactly(
            "/" + IpInfoDownload.DATABASE_PATH + "?token=" + TOKEN,
            FakeDownloadServer.SIGNED_DATABASE_PATH);
    assertThat(filesIn(scratch)).containsExactly(ipInfo.file());
  }

  /// An unchanged checksum costs no download, a changed one downloads the new database
  @Test
  void refreshDownloadsOnlyAChangedDatabase() {
    server.ipInfoDatabase(TOKEN, database);
    downloads.downloadMissing(List.of(ipInfo));
    server.requests().clear();
    downloads.refreshPeriodically(List.of(ipInfo));
    time.advanceMillis(REFRESH_JITTER_MILLIS);
    assertThat(server.requests())
        .extracting(FakeDownloadServer.Request::path)
        .containsExactly("/" + IpInfoDownload.CHECKSUMS_PATH + "?token=" + TOKEN);

    server.ipInfoDatabase(TOKEN, newerDatabase);
    time.advanceMillis(REFRESH_INTERVAL_MILLIS + REFRESH_JITTER_MILLIS);
    assertThat(ipInfo.file()).hasBinaryContent(newerDatabase);
    assertThat(server.requests()).hasSize(4);
  }

  /// A failed checksum request is logged, the database is downloaded anyway
  @Test
  void failedChecksumRequestDownloads() {
    server.ipInfoDatabase(TOKEN, database);
    downloads.downloadMissing(List.of(ipInfo));
    server.ipInfoDatabase(TOKEN, newerDatabase);
    server.reply(
        "/" + IpInfoDownload.CHECKSUMS_PATH + "?token=" + TOKEN,
        FakeDownloadServer.Reply.status(500));
    downloads.refreshPeriodically(List.of(ipInfo));
    time.advanceMillis(REFRESH_JITTER_MILLIS);
    assertThat(ipInfo.file()).hasBinaryContent(newerDatabase);
    assertThat(logs.messages(IpInfoDownload.class))
        .containsExactly(IpInfoDownload.CHECKSUM_FAILED + "HTTP status 500");
  }

  /// An answer of the checksum endpoint without a valid checksum is a failed request
  @Test
  void checksumWithoutHexDownloads() {
    server.ipInfoDatabase(TOKEN, database);
    downloads.downloadMissing(List.of(ipInfo));
    server.reply(
        "/" + IpInfoDownload.CHECKSUMS_PATH + "?token=" + TOKEN,
        FakeDownloadServer.Reply.ok("{\"checksums\": {\"sha256\": \"xyz\"}}".getBytes()));
    server.requests().clear();
    downloads.refreshPeriodically(List.of(ipInfo));
    time.advanceMillis(REFRESH_JITTER_MILLIS);
    assertThat(server.requests()).hasSize(3);
    assertThat(logs.messages(IpInfoDownload.class))
        .containsExactly(IpInfoDownload.CHECKSUM_FAILED + IllegalArgumentException.class.getName());
  }

  /// A database the reader refuses is not renamed into place, the copy stays
  @Test
  void brokenDatabaseIsRejected() {
    server.ipInfoDatabase(TOKEN, database);
    downloads.downloadMissing(List.of(ipInfo));
    server.ipInfoDatabase(TOKEN, "not a database".getBytes());
    downloads.refreshPeriodically(List.of(ipInfo));
    time.advanceMillis(REFRESH_JITTER_MILLIS);
    assertThat(ipInfo.file()).hasBinaryContent(database);
    assertThat(filesIn(scratch)).containsExactly(ipInfo.file());
    assertThat(failures(IpInfoDownload.SOURCE)).isOne();
    assertThat(logs.messages(ScratchDownloads.class))
        .singleElement(InstanceOfAssertFactories.STRING)
        .startsWith("Download of ipinfo failed: database rejected:");
  }

  /// A refused download, e.g. a wrong token, is logged with the status; neither the log nor the
  /// source show the token
  @Test
  void refusedDownloadDoesNotRevealTheToken() {
    downloads.downloadMissing(List.of(ipInfo));
    assertThat(logs.messages(ScratchDownloads.class))
        .containsExactly("Download of ipinfo failed: HTTP status 404");
    assertThat(logs.messages()).noneMatch(message -> message.contains(TOKEN));
    assertThat(ipInfo.toString()).doesNotContain(TOKEN);
    assertThat(failures(IpInfoDownload.SOURCE)).isOne();
  }

  // helpers

  /// Serves each tier zip with `reply`, with the release time
  private void serveRelease(Function<byte[], FakeDownloadServer.Reply> reply) {
    for (String tier : TIERS) {
      server.crawlerZip(
          tier, reply.apply(zipsByTier.get(tier)).withHeader("Last-Modified", RELEASED));
    }
  }

  private Path zip(String tier) {
    return crawlers.directory().resolve(KnownCrawlersDownload.FILE_PREFIX + tier + ".zip");
  }

  /// The files of a directory, so a test sees a temporary file left behind
  private static List<Path> filesIn(Path directory) {
    try (Stream<Path> files = Files.list(directory)) {
      return files.filter(Files::isRegularFile).sorted().toList();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private double failures(String source) {
    return failures(downloads, source);
  }

  /// The value of `sensepitch_download_failures_total` for `source`
  private static double failures(ScratchDownloads downloads, String source) {
    PrometheusRegistry registry = new PrometheusRegistry();
    downloads.registerCollectors(registry::register);
    return registry.scrape().stream()
        .flatMap(snapshot -> snapshot.getDataPoints().stream())
        .filter(point -> source.equals(point.getLabels().get("source")))
        .mapToDouble(point -> ((CounterSnapshot.CounterDataPointSnapshot) point).getValue())
        .sum();
  }
}
