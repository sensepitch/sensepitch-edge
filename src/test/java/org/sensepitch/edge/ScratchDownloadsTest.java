package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.sensepitch.edge.ScratchDownloads.REFRESH_INTERVAL_MILLIS;
import static org.sensepitch.edge.ScratchDownloads.REFRESH_JITTER_MILLIS;
import static org.sensepitch.edge.ScratchDownloads.RETRY_INITIAL_MILLIS;

import io.netty.handler.codec.DateFormatter;
import io.prometheus.metrics.model.registry.PrometheusRegistry;
import io.prometheus.metrics.model.snapshots.CounterSnapshot;
import io.prometheus.metrics.model.snapshots.DataPointSnapshot;
import io.prometheus.metrics.model.snapshots.GaugeSnapshot;
import io.prometheus.metrics.model.snapshots.Unit;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/// The downloads into the scratch directory against [FakeDownloadServer] on loopback, on the
/// simulated clock of [FakeTime]: the refreshes run on the test thread when the test moves the
/// clock, so no test waits real time. The jitter is always the largest, so the delays are the
/// bounds of the design: a refresh every interval plus that jitter after the last successful
/// check, also the first one after a download at the start, which stores the check in the
/// [DownloadState]; without a state the first refresh after [ScratchDownloads#REFRESH_JITTER_MILLIS];
/// the retries after 60, 120 and 240 seconds. The integration
/// into the start and the reload is tested in `ScratchDirectoryProxyTest`, the configuration in
/// `ScratchDirectoryConfigTest`.
///
/// @author Jens Wilke
class ScratchDownloadsTest {

  /// The largest value, see the class doc
  static final RandomNumberProvider LARGEST = bound -> bound - 1;

  /// The smallest step of the clock, which does not take a step of `0`: it runs a download that
  /// is due at once, e.g. of a missing copy
  static final long MOMENT = 1;

  /// The delay of a refresh after a successful check, the interval plus the largest jitter
  static final long REGULAR = REFRESH_INTERVAL_MILLIS + REFRESH_JITTER_MILLIS;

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

  /// The sources the listener was told about, see [#newDownloads()]
  List<String> arrivals = new ArrayList<>();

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
    downloads = newDownloads();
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

  /// A missing release is logged as a warning and downloaded at once, in the background: the
  /// scheduling returns before the download, which the listener reports. The tiers carry the
  /// release time and are read as the release.
  @Test
  void missingReleaseIsDownloaded() throws IOException {
    serveRelease(FakeDownloadServer.Reply::ok);
    downloads.refreshPeriodically(List.of(crawlers));
    assertThat(server.requests()).as("not on the calling thread").isEmpty();
    assertThat(warnings())
        .containsExactly(
            ScratchDownloads.COPY_MISSING
                + KnownCrawlersDownload.SOURCE
                + " in "
                + crawlers.directory()
                + ", downloading it automatically, not ready until it is in place");
    time.advanceMillis(MOMENT);
    assertThat(arrivals).containsExactly(KnownCrawlersDownload.SOURCE);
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
    assertThat(logs.messages(ScratchDownloads.class))
        .last()
        .isEqualTo(ScratchDownloads.NEW_COPY + KnownCrawlersDownload.SOURCE);
    assertThat(gauge(ScratchDownloads.LAST_CHECK_METRIC, KnownCrawlersDownload.SOURCE))
        .isEqualTo(now());
    assertThat(gauge(ScratchDownloads.LAST_UPDATE_METRIC, KnownCrawlersDownload.SOURCE))
        .isEqualTo(now());
  }

  /// A copy in place is used without a warning, a restart needs no network
  @Test
  void presentReleaseIsNotDownloadedAtTheStart() {
    serveRelease(FakeDownloadServer.Reply::ok);
    downloadAtStart(crawlers);
    server.requests().clear();
    logs.clear();
    downloadAtStart(crawlers);
    assertThat(server.requests()).isEmpty();
    assertThat(warnings()).isEmpty();
  }

  /// The refresh asks with the release time of the copy; a `304` keeps it, the next refresh
  /// follows after the interval plus the jitter. The check is recorded, the update keeps the
  /// time of the download.
  @Test
  void refreshIsConditionalAndRegular() {
    serveRelease(FakeDownloadServer.Reply::ok);
    downloadAtStart(crawlers);
    double downloaded = now();
    serveRelease(_ -> FakeDownloadServer.Reply.status(304));
    server.requests().clear();
    logs.clear();
    downloads.refreshPeriodically(List.of(crawlers));
    assertThat(logs.messages(ScratchDownloads.class))
        .containsExactly(
            ScratchDownloads.REFRESH_SCHEDULED
                + KnownCrawlersDownload.SOURCE
                + " in PT12H, then every PT11H plus up to PT1H");

    time.advanceMillis(REGULAR - 1);
    assertThat(server.requests()).isEmpty();
    time.advanceMillis(1);
    assertThat(server.requests())
        .extracting(FakeDownloadServer.Request::ifModifiedSince)
        .containsExactly(RELEASED, RELEASED, RELEASED);
    assertThat(zip("tier1")).hasBinaryContent(zipsByTier.get("tier1"));
    assertThat(logs.messages(ScratchDownloads.class))
        .last()
        .isEqualTo(ScratchDownloads.COPY_CURRENT + KnownCrawlersDownload.SOURCE);
    assertThat(gauge(ScratchDownloads.LAST_CHECK_METRIC, KnownCrawlersDownload.SOURCE))
        .isEqualTo(now())
        .isGreaterThan(downloaded);
    assertThat(gauge(ScratchDownloads.LAST_UPDATE_METRIC, KnownCrawlersDownload.SOURCE))
        .isEqualTo(downloaded);

    server.requests().clear();
    time.advanceMillis(REGULAR - 1);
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
    downloadAtStart(crawlers);
    server.crawlerZip("tier1", FakeDownloadServer.Reply.ok(zipsByTier.get("tier2")));
    downloads.refreshPeriodically(List.of(crawlers));
    time.advanceMillis(REGULAR);
    assertThat(zip("tier1")).hasBinaryContent(zipsByTier.get("tier2"));
    assertThat(Files.getLastModifiedTime(zip("tier1")).toMillis())
        .isGreaterThan(DateFormatter.parseHttpDate(RELEASED).getTime());
    assertThat(filesIn(crawlers.directory())).hasSize(TIERS.size());
    assertThat(arrivals).containsExactly(KnownCrawlersDownload.SOURCE);
  }

  /// A failed download at the start is counted and logged with the status; the tier downloaded
  /// before is not renamed into place, a release is complete or not there, and the tiers after
  /// are not asked for. Whether the start goes on is decided where the configuration reads the
  /// copy, see `ScratchDirectoryProxyTest`.
  @Test
  void failedDownloadAtTheStartIsCounted() throws IOException {
    serveRelease(FakeDownloadServer.Reply::ok);
    server.crawlerZip("tier2", FakeDownloadServer.Reply.status(503));
    downloadAtStart(crawlers);
    assertThat(filesIn(crawlers.directory())).isEmpty();
    assertThat(server.requests()).hasSize(2);
    assertThat(failures(KnownCrawlersDownload.SOURCE)).isOne();
    assertThat(failureLines())
        .containsExactly(
            "Download of known_crawlers failed: sensepitch-known-crawlers-tier2.zip: HTTP status"
                + " 503");
  }

  /// A downloaded zip the reader refuses is not renamed into place, the copy stays
  /// A refresh whose new tier 1 arrived but whose tier 2 failed keeps the old tier 1: the
  /// directory never holds tiers of two releases. A failure records neither a check nor an
  /// update.
  @Test
  void failedRefreshKeepsTheWholeRelease() throws IOException {
    serveRelease(FakeDownloadServer.Reply::ok);
    downloadAtStart(crawlers);
    double downloaded = now();
    server.crawlerZip("tier1", FakeDownloadServer.Reply.ok(zipsByTier.get("tier3")));
    server.crawlerZip("tier2", FakeDownloadServer.Reply.status(503));
    downloads.refreshPeriodically(List.of(crawlers));
    time.advanceMillis(REGULAR);
    assertThat(failures(KnownCrawlersDownload.SOURCE)).isOne();
    assertThat(zip("tier1")).hasBinaryContent(zipsByTier.get("tier1"));
    assertThat(filesIn(crawlers.directory())).hasSize(TIERS.size());
    assertThat(now()).isGreaterThan(downloaded);
    assertThat(gauge(ScratchDownloads.LAST_CHECK_METRIC, KnownCrawlersDownload.SOURCE))
        .isEqualTo(downloaded);
    assertThat(gauge(ScratchDownloads.LAST_UPDATE_METRIC, KnownCrawlersDownload.SOURCE))
        .isEqualTo(downloaded);
  }

  @Test
  void brokenZipIsRejected() throws IOException {
    serveRelease(FakeDownloadServer.Reply::ok);
    downloadAtStart(crawlers);
    server.crawlerZip("tier1", FakeDownloadServer.Reply.ok("not a zip".getBytes()));
    downloads.refreshPeriodically(List.of(crawlers));
    time.advanceMillis(REGULAR);
    assertThat(zip("tier1")).hasBinaryContent(zipsByTier.get("tier1"));
    assertThat(filesIn(crawlers.directory())).hasSize(TIERS.size());
    assertThat(failures(KnownCrawlersDownload.SOURCE)).isOne();
    assertThat(failureLines())
        .singleElement(InstanceOfAssertFactories.STRING)
        .startsWith(
            "Download of known_crawlers failed: sensepitch-known-crawlers-tier1.zip rejected:");
  }

  /// After a failure three retries with a growing backoff, then the regular interval
  @Test
  void failedRefreshIsRetriedThreeTimes() {
    serveRelease(FakeDownloadServer.Reply::ok);
    downloadAtStart(crawlers);
    serveRelease(_ -> FakeDownloadServer.Reply.status(500));
    server.requests().clear();
    downloads.refreshPeriodically(List.of(crawlers));
    time.advanceMillis(REGULAR);
    assertThat(server.requests()).hasSize(1);
    for (int retry = 0; retry < ScratchDownloads.MAX_RETRIES; retry++) {
      long backoff = RETRY_INITIAL_MILLIS << retry;
      time.advanceMillis(backoff - 1);
      assertThat(server.requests()).as("before retry %d", retry).hasSize(1 + retry);
      time.advanceMillis(1);
      assertThat(server.requests()).as("retry %d", retry).hasSize(2 + retry);
    }
    time.advanceMillis(REGULAR - 1);
    assertThat(server.requests()).hasSize(1 + ScratchDownloads.MAX_RETRIES);
    time.advanceMillis(1);
    assertThat(server.requests()).hasSize(2 + ScratchDownloads.MAX_RETRIES);
    assertThat(failures(KnownCrawlersDownload.SOURCE)).isEqualTo(2 + ScratchDownloads.MAX_RETRIES);
  }

  /// A source whose first download failed, without a copy, is retried after the first retry
  /// delay, not after the jitter
  @Test
  void missingReleaseIsRetriedSoon() {
    downloads.refreshPeriodically(List.of(crawlers));
    time.advanceMillis(MOMENT);
    assertThat(failures(KnownCrawlersDownload.SOURCE)).isOne();
    serveRelease(FakeDownloadServer.Reply::ok);
    time.advanceMillis(RETRY_INITIAL_MILLIS - 1);
    assertThat(crawlers.present()).isFalse();
    time.advanceMillis(1);
    assertThat(crawlers.present()).isTrue();
  }

  /// Without a copy the edge is not ready: the retries do not stop after
  /// [ScratchDownloads#MAX_RETRIES], they go on at the cap of the backoff. The copy that arrives
  /// is reported to the listener, so the proxy reads it.
  @Test
  void missingReleaseIsRetriedAtTheCap() {
    downloads.refreshPeriodically(List.of(crawlers));
    time.advanceMillis(MOMENT);
    int attempts = 1;
    for (long backoff = RETRY_INITIAL_MILLIS;
        backoff < ScratchDownloads.RETRY_MAX_MILLIS;
        backoff <<= 1) {
      time.advanceMillis(backoff);
      attempts++;
      assertThat(server.requests()).as("attempt %d", attempts).hasSize(attempts);
    }
    assertThat(attempts).isGreaterThan(ScratchDownloads.MAX_RETRIES + 1);
    time.advanceMillis(ScratchDownloads.RETRY_MAX_MILLIS - 1);
    assertThat(server.requests()).hasSize(attempts);
    assertThat(arrivals).isEmpty();
    serveRelease(FakeDownloadServer.Reply::ok);
    time.advanceMillis(1);
    assertThat(crawlers.present()).isTrue();
    assertThat(arrivals).containsExactly(KnownCrawlersDownload.SOURCE);
  }

  // the state file

  /// A restart finds the state: the gauges are there at once, and the next refresh comes the
  /// interval plus the jitter after the stored check, not within the jitter
  @Test
  void restartRestoresGaugesAndSchedule() throws IOException {
    serveRelease(FakeDownloadServer.Reply::ok);
    downloadAtStart(crawlers);
    double downloaded = now();
    Instant downloadedAt = time.clock().instant();
    assertThat(DownloadState.read(crawlers.stateFile()))
        .contains(new DownloadState(downloadedAt, downloadedAt));

    // a new instance on the same clock is the restart; the first scheduled nothing
    long stopped = TimeUnit.HOURS.toMillis(2);
    time.advanceMillis(stopped);
    downloads = newDownloads();
    serveRelease(_ -> FakeDownloadServer.Reply.status(304));
    server.requests().clear();
    downloads.refreshPeriodically(List.of(crawlers));
    assertThat(gauge(ScratchDownloads.LAST_CHECK_METRIC, KnownCrawlersDownload.SOURCE))
        .isEqualTo(downloaded);
    assertThat(gauge(ScratchDownloads.LAST_UPDATE_METRIC, KnownCrawlersDownload.SOURCE))
        .isEqualTo(downloaded);
    time.advanceMillis(REGULAR - stopped - 1);
    assertThat(server.requests()).isEmpty();
    time.advanceMillis(1);
    assertThat(server.requests()).hasSize(TIERS.size());
    assertThat(DownloadState.read(crawlers.stateFile()).orElseThrow().lastUpdate())
        .as("a current copy keeps the time of the update")
        .isEqualTo(downloadedAt);
  }

  /// A state whose check is overdue or unreadable gives the first refresh within the jitter, a
  /// check in the future at most the regular delay
  @ParameterizedTest
  @CsvSource({
    "{\"lastCheck\":\"2000-01-01T00:00:00Z\"}, 3600000, false",
    "{\"lastCheck\":\"9999-01-01T00:00:00Z\"}, 43200000, false",
    "{\"lastCheck\":\"yesterday\"}, 3600000, true",
    "not json, 3600000, true"
  })
  void stateDecidesTheFirstRefresh(String state, long firstRefreshMillis, boolean warned)
      throws IOException {
    serveRelease(_ -> FakeDownloadServer.Reply.status(304));
    placeRelease();
    Files.writeString(crawlers.stateFile(), state);
    downloads.refreshPeriodically(List.of(crawlers));
    time.advanceMillis(firstRefreshMillis - 1);
    assertThat(server.requests()).isEmpty();
    time.advanceMillis(1);
    assertThat(server.requests()).hasSize(TIERS.size());
    assertThat(warnings())
        .filteredOn(message -> message.startsWith(ScratchDownloads.STATE_UNREADABLE))
        .hasSize(warned ? 1 : 0);
    assertThat(DownloadState.read(crawlers.stateFile()).orElseThrow().lastCheck())
        .isEqualTo(time.clock().instant());
  }

  /// A state that cannot be written is logged, the download counts as a success
  @Test
  void unwritableStateIsLogged() throws IOException {
    Files.createDirectories(crawlers.stateFile().resolve("occupied"));
    serveRelease(FakeDownloadServer.Reply::ok);
    downloadAtStart(crawlers);
    assertThat(crawlers.present()).isTrue();
    assertThat(failures(KnownCrawlersDownload.SOURCE)).isZero();
    assertThat(warnings())
        .filteredOn(message -> message.startsWith(ScratchDownloads.STATE_NOT_WRITTEN))
        .singleElement(InstanceOfAssertFactories.STRING)
        .startsWith(ScratchDownloads.STATE_NOT_WRITTEN + KnownCrawlersDownload.SOURCE);
  }

  /// An equal source of a reload keeps its schedule, a removed one is cancelled, close stops all
  @Test
  void reloadKeepsAnEqualSourceAndCancelsARemovedOne() throws IOException {
    serveRelease(FakeDownloadServer.Reply::ok);
    downloadAtStart(crawlers);
    // copies without a state, as placed by hand: both are refreshed first within the jitter
    Files.delete(crawlers.stateFile());
    Files.write(ipInfo.file(), database);
    server.requests().clear();
    serveRelease(_ -> FakeDownloadServer.Reply.status(304));
    downloads.refreshPeriodically(List.of(crawlers, ipInfo));
    time.advanceMillis(REFRESH_JITTER_MILLIS - 1);
    downloads.refreshPeriodically(
        List.of(new KnownCrawlersDownload(crawlers.directory(), crawlers.baseUri())));
    time.advanceMillis(1);
    assertThat(server.requests()).hasSize(TIERS.size());
    assertThat(logs.messages(ScratchDownloads.class))
        .filteredOn(message -> message.startsWith(ScratchDownloads.REFRESH_SCHEDULED))
        .as("scheduled once per new source, an equal one keeps its schedule")
        .hasSize(2);
    downloads.close();
    time.advanceMillis(REGULAR);
    assertThat(server.requests()).hasSize(TIERS.size());
  }

  /// A failure that is no [DownloadException] is logged with its class only
  @Test
  void otherFailureIsLoggedWithItsClass() throws IOException {
    Files.writeString(crawlers.directory(), "a file, no directory");
    downloadAtStart(crawlers);
    assertThat(failureLines())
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
    downloadAtStart(unreachable);
    assertThat(failureLines())
        .containsExactly("Download of known_crawlers failed: java.net.ConnectException");
  }

  /// Close interrupts a download in progress on the download thread: the thread ends while the
  /// server still holds the body, nothing is counted
  @Test
  void closeInterruptsTheRunningDownload() throws Exception {
    serveRelease(FakeDownloadServer.Reply::ok);
    downloadAtStart(crawlers);
    CountDownLatch body = new CountDownLatch(1);
    // one byte: released after the test, the body is written at once, whether or not the
    // cancelled client still reads, so stopping the server does not wait for it
    server.crawlerZip("tier1", FakeDownloadServer.Reply.ok(new byte[] {1}).holdBodyOn(body));
    server.requests().clear();
    // without a state the refresh comes within the jitter, at once with no jitter
    Files.delete(crawlers.stateFile());
    ScheduledExecutorService thread = Executors.newSingleThreadScheduledExecutor();
    ScratchDownloads running =
        new ScratchDownloads(
            thread, _ -> 0, TestingParameters.OUT_OF_REACH, Clock.systemUTC(), this::arrived);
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
    downloadAtStart(ipInfo);
    assertThat(ipInfo.file()).hasBinaryContent(database);
    assertThat(server.requests())
        .extracting(FakeDownloadServer.Request::path)
        .containsExactly(
            "/" + IpInfoDownload.DATABASE_PATH + "?token=" + TOKEN,
            FakeDownloadServer.SIGNED_DATABASE_PATH);
    assertThat(filesIn(scratch)).containsExactly(ipInfo.stateFile(), ipInfo.file());
  }

  /// An unchanged checksum costs no download, a changed one downloads the new database
  @Test
  void refreshDownloadsOnlyAChangedDatabase() {
    server.ipInfoDatabase(TOKEN, database);
    downloadAtStart(ipInfo);
    server.requests().clear();
    downloads.refreshPeriodically(List.of(ipInfo));
    time.advanceMillis(REGULAR);
    assertThat(server.requests())
        .extracting(FakeDownloadServer.Request::path)
        .containsExactly("/" + IpInfoDownload.CHECKSUMS_PATH + "?token=" + TOKEN);
    assertThat(logs.messages(ScratchDownloads.class))
        .last()
        .isEqualTo(ScratchDownloads.COPY_CURRENT + IpInfoDownload.SOURCE);

    server.ipInfoDatabase(TOKEN, newerDatabase);
    time.advanceMillis(REGULAR);
    assertThat(ipInfo.file()).hasBinaryContent(newerDatabase);
    assertThat(server.requests()).hasSize(4);
    assertThat(logs.messages(ScratchDownloads.class))
        .last()
        .isEqualTo(ScratchDownloads.NEW_COPY + IpInfoDownload.SOURCE);
    assertThat(gauge(ScratchDownloads.LAST_UPDATE_METRIC, IpInfoDownload.SOURCE)).isEqualTo(now());
  }

  /// A failed checksum request is logged, the database is downloaded anyway
  @Test
  void failedChecksumRequestDownloads() {
    server.ipInfoDatabase(TOKEN, database);
    downloadAtStart(ipInfo);
    server.ipInfoDatabase(TOKEN, newerDatabase);
    server.reply(
        "/" + IpInfoDownload.CHECKSUMS_PATH + "?token=" + TOKEN,
        FakeDownloadServer.Reply.status(500));
    downloads.refreshPeriodically(List.of(ipInfo));
    time.advanceMillis(REGULAR);
    assertThat(ipInfo.file()).hasBinaryContent(newerDatabase);
    assertThat(logs.messages(IpInfoDownload.class))
        .containsExactly(IpInfoDownload.CHECKSUM_FAILED + "HTTP status 500");
  }

  /// An answer of the checksum endpoint without a valid checksum is a failed request
  @Test
  void checksumWithoutHexDownloads() {
    server.ipInfoDatabase(TOKEN, database);
    downloadAtStart(ipInfo);
    server.reply(
        "/" + IpInfoDownload.CHECKSUMS_PATH + "?token=" + TOKEN,
        FakeDownloadServer.Reply.ok("{\"checksums\": {\"sha256\": \"xyz\"}}".getBytes()));
    server.requests().clear();
    downloads.refreshPeriodically(List.of(ipInfo));
    time.advanceMillis(REGULAR);
    assertThat(server.requests()).hasSize(3);
    assertThat(logs.messages(IpInfoDownload.class))
        .containsExactly(IpInfoDownload.CHECKSUM_FAILED + IllegalArgumentException.class.getName());
  }

  /// A database the reader refuses is not renamed into place, the copy stays
  @Test
  void brokenDatabaseIsRejected() {
    server.ipInfoDatabase(TOKEN, database);
    downloadAtStart(ipInfo);
    server.ipInfoDatabase(TOKEN, "not a database".getBytes());
    downloads.refreshPeriodically(List.of(ipInfo));
    time.advanceMillis(REGULAR);
    assertThat(ipInfo.file()).hasBinaryContent(database);
    assertThat(filesIn(scratch)).containsExactly(ipInfo.stateFile(), ipInfo.file());
    assertThat(failures(IpInfoDownload.SOURCE)).isOne();
    assertThat(failureLines())
        .singleElement(InstanceOfAssertFactories.STRING)
        .startsWith("Download of ipinfo failed: database rejected:");
  }

  /// A refused download, e.g. a wrong token, is logged with the status; neither the log nor the
  /// source show the token
  @Test
  void refusedDownloadDoesNotRevealTheToken() {
    downloadAtStart(ipInfo);
    assertThat(failureLines()).containsExactly("Download of ipinfo failed: HTTP status 404");
    assertThat(logs.messages()).noneMatch(message -> message.contains(TOKEN));
    assertThat(ipInfo.toString()).doesNotContain(TOKEN);
    assertThat(failures(IpInfoDownload.SOURCE)).isOne();
  }

  // helpers

  /// The lines of failed downloads, without the warnings about missing copies
  private List<String> failureLines() {
    return warnings().stream().filter(message -> message.startsWith("Download of ")).toList();
  }

  /// What the start does: schedules the sources, which downloads a missing copy at once, then
  /// cancels the schedule, so the test sets up the refreshes it is about. The listener calls are
  /// forgotten, `missingReleaseIsDownloaded` checks them at the start.
  private void downloadAtStart(DownloadSource... sources) {
    downloads.refreshPeriodically(List.of(sources));
    time.advanceMillis(MOMENT);
    downloads.refreshPeriodically(List.of());
    arrivals.clear();
  }

  /// The downloads on the simulated clock, the listener records the new copies in [#arrivals]
  private ScratchDownloads newDownloads() {
    return new ScratchDownloads(
        time.scheduler(), LARGEST, TestingParameters.EVENT_TIMEOUT, time.clock(), this::arrived);
  }

  private void arrived(DownloadSource source) {
    arrivals.add(source.name());
  }

  /// The release fixture in the directory, as a download leaves it, without a state
  private void placeRelease() throws IOException {
    Files.createDirectories(crawlers.directory());
    for (String tier : TIERS) {
      Files.write(zip(tier), zipsByTier.get(tier));
    }
  }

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
    return points(downloads, ScratchDownloads.FAILURES_METRIC, source)
        .mapToDouble(point -> ((CounterSnapshot.CounterDataPointSnapshot) point).getValue())
        .sum();
  }

  /// The value of a time stamp gauge for `source`, `null` if it has no series yet
  private Double gauge(String metric, String source) {
    return points(downloads, metric, source)
        .map(point -> ((GaugeSnapshot.GaugeDataPointSnapshot) point).getValue())
        .findFirst()
        .orElse(null);
  }

  /// The data points of `metric` for `source`
  private static Stream<? extends DataPointSnapshot> points(
      ScratchDownloads downloads, String metric, String source) {
    PrometheusRegistry registry = new PrometheusRegistry();
    downloads.registerCollectors(registry::register);
    return registry.scrape().stream()
        .filter(snapshot -> metric.equals(snapshot.getMetadata().getName()))
        .flatMap(snapshot -> snapshot.getDataPoints().stream())
        .filter(point -> source.equals(point.getLabels().get(ScratchDownloads.SOURCE_LABEL)));
  }

  /// The time of the simulated clock, as the gauges record it
  private double now() {
    return Unit.millisToSeconds(time.clock().instant().toEpochMilli());
  }

  /// The warnings of [ScratchDownloads], the failures without the lines of the successes
  private List<String> warnings() {
    return logs.entries().stream()
        .filter(entry -> entry.info().level() == System.Logger.Level.WARNING)
        .filter(entry -> ScratchDownloads.class.getName().equals(entry.source()))
        .map(LogCapture.Entry::message)
        .toList();
  }
}
