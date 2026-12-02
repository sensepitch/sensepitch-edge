package org.sensepitch.edge;

import io.prometheus.metrics.core.metrics.Counter;
import io.prometheus.metrics.model.registry.Collector;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;

/// Downloads the data of the configuration into [ProcessConfig#scratchDirectory()] and refreshes
/// it, see `doc/design/common-scratchdir-and-automatic-refresh.md`: the Sensepitch Known
/// Crawlers release, [KnownCrawlersDownload], when `ipLookup.knownCrawlers` is not configured,
/// and the IPinfo Lite database, [IpInfoDownload], with `ipLookup.ipInfo.token`.
///
/// - Start and reload: a source without a copy is downloaded before the configuration is built,
///   see [#downloadMissing(List)], on the calling thread. If that fails, the configuration finds
///   no copy: the start fails or the reload is rejected, as with a missing configured file;
///   only the crawler release in the default scratch directory of the host may be missing, see
///   [EdgeState], and the refresh retries it soon. A copy in place is used, so a restart needs
///   no network.
/// - Refresh: once the configuration is active, [#refreshPeriodically(List)] schedules each source
///   on the download thread, first after a random delay of up to one hour
///   ([#REFRESH_JITTER_MILLIS]), then every 11 hours ([#REFRESH_INTERVAL_MILLIS]) plus up to that
///   jitter after the last attempt, so the instances of a fleet do not download at the same
///   moment. A reload keeps the schedule of an equal source, cancels a removed one.
/// - Failure: the copy in place stays; a retry follows with a [Backoff] from 60 seconds
///   ([#RETRY_INITIAL_MILLIS]) up to one hour ([#RETRY_MAX_MILLIS]), at most [#MAX_RETRIES] in a
///   row, then the regular interval. Each failure is counted in
///   `sensepitch_download_failures_total{source}` and logged with the source and the HTTP
///   status, the reason of the rejection or the exception class, never the URL.
///
/// A new copy is renamed into place, [ConfigFileWatcher] notices it and reloads. Downloads run
/// one at a time, a download on the calling thread waits for one on the download thread.
///
/// @author Jens Wilke
public final class ScratchDownloads implements HasMultipleMetrics, AutoCloseable {

  private static final ProxyLogger LOG = ProxyLogger.get(ScratchDownloads.class);

  /// Ends the name of a file being downloaded, in the directory of its destination
  static final String TEMPORARY_SUFFIX = ".download";

  static final long REFRESH_INTERVAL_MILLIS = TimeUnit.HOURS.toMillis(11);

  static final long REFRESH_JITTER_MILLIS = TimeUnit.HOURS.toMillis(1);

  static final long RETRY_INITIAL_MILLIS = TimeUnit.SECONDS.toMillis(60);

  static final long RETRY_MAX_MILLIS = TimeUnit.HOURS.toMillis(1);

  /// Retries after a failed refresh; three in each of two intervals a day stay within IPinfo's
  /// ten downloads a day
  static final int MAX_RETRIES = 3;

  /// Bound of one request with its complete response; the IPinfo Lite database has about 22 MB
  static final Duration DOWNLOAD_TIMEOUT = Duration.ofMinutes(10);

  static final String THREAD_NAME = "scratch-downloads";

  private final ScheduledExecutorService scheduler;
  private final RandomNumberProvider random;
  private final Backoff retryBackoff;
  private final Duration timeout;

  private final Counter failures =
      Counter.builder()
          .name("sensepitch_download_failures")
          .help("Failed downloads into the scratch directory by source, the active copy stays")
          .labelNames("source")
          .build();

  /// Held during a download, so the calling thread of [#downloadMissing] and the download thread
  /// never write the same file at the same time
  private final Object downloadLock = new Object();

  private final Object lock = new Object();

  // guarded by lock
  /// The next refresh of each scheduled source
  private final Map<DownloadSource, ScheduledFuture<?>> refreshesBySource = new HashMap<>();

  /// Created with the first download, so a proxy without downloads starts no client thread
  private HttpClient client;

  /// The production setup: one daemon thread, jitter from [RandomNumberProvider#THREAD_LOCAL],
  /// requests bounded by [#DOWNLOAD_TIMEOUT]
  static ScratchDownloads create() {
    return new ScratchDownloads(
        Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name(THREAD_NAME).daemon().factory()),
        RandomNumberProvider.THREAD_LOCAL,
        DOWNLOAD_TIMEOUT);
  }

  /// @param scheduler runs the refreshes, one thread; tests pass a simulated clock, see `FakeTime`
  /// @param random the jitter of the interval and of the retries
  /// @param timeout bound of one request, see [DownloadClient]
  ScratchDownloads(
      ScheduledExecutorService scheduler, RandomNumberProvider random, Duration timeout) {
    this.scheduler = scheduler;
    this.random = random;
    this.timeout = timeout;
    retryBackoff = new Backoff(RETRY_INITIAL_MILLIS, RETRY_MAX_MILLIS, random);
  }

  /// The directory downloads go to, for [ProxyConfig.Builder] and [#sources]
  ///
  /// @return `null` without a scratch directory or with automatic downloads disabled
  static Path downloadDirectory(ProcessConfig process) {
    return process.scratchDirectory() == null || process.disableAutomaticDownloads()
        ? null
        : Path.of(process.scratchDirectory());
  }

  // the API for the proxy, on start and reload

  /// The sources a built configuration downloads, the list of all source types; each source
  /// decides from the configuration whether it is downloaded.
  ///
  /// @param files reads the token, so a changed token file reloads
  List<DownloadSource> sources(ProxyConfig config, ConfigFiles files) {
    Path scratch = downloadDirectory(config.process());
    if (scratch == null) {
      return List.of();
    }
    return Stream.of(
            KnownCrawlersDownload.of(config.ipLookup(), scratch),
            IpInfoDownload.of(config.ipLookup(), files))
        .flatMap(Optional::stream)
        .toList();
  }

  /// Downloads each source without a copy, before the configuration that reads it is built. A
  /// failure is counted and logged only: whether the edge can do without the copy is decided
  /// where the configuration reads it, see [EdgeState]. An interrupt ends the downloads and
  /// leaves the interrupt status set.
  void downloadMissing(List<DownloadSource> sources) {
    for (DownloadSource source : sources) {
      if (!source.present()) {
        try {
          download(source);
        } catch (IOException | RuntimeException e) {
          countFailure(source, e);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return;
        }
      }
    }
  }

  /// Schedules the refreshes of the active configuration's sources: a new source first after
  /// the jitter, or after the first retry delay if it has no copy, because its first download
  /// failed; an equal one keeps its schedule, the others are cancelled
  void refreshPeriodically(List<DownloadSource> sources) {
    synchronized (lock) {
      // a series per configured source from its start, so a rate over the counter sees the first
      // failure
      sources.forEach(source -> failures.labelValues(source.name()));
      refreshesBySource
          .entrySet()
          .removeIf(
              entry -> {
                if (sources.contains(entry.getKey())) {
                  return false;
                }
                entry.getValue().cancel(false);
                return true;
              });
      for (DownloadSource source : sources) {
        refreshesBySource.computeIfAbsent(
            source,
            _ ->
                source.present()
                    ? scheduleRefresh(source, random.random(REFRESH_JITTER_MILLIS + 1), 0)
                    : scheduleRefresh(source, retryBackoff.delayMillis(0, 0), 1));
      }
    }
  }

  /// Stops the refreshes, interrupts a running download and releases the client. A download
  /// interrupted leaves its temporary file, the next one replaces it. The interrupted download
  /// cancels its request itself, see [DownloadClient]; the client is shut down without aborting
  /// it, so the download always ends by the interrupt and not, depending on timing, by a failed
  /// request that would be counted.
  @Override
  public void close() {
    HttpClient running;
    synchronized (lock) {
      refreshesBySource.values().forEach(refresh -> refresh.cancel(false));
      refreshesBySource.clear();
      running = client;
    }
    scheduler.shutdownNow();
    if (running != null) {
      running.shutdown();
    }
  }

  @Override
  public void registerCollectors(Consumer<Collector> consumer) {
    consumer.accept(failures);
  }

  // the refresh on the download thread

  /// Refreshes a source and schedules its next refresh, on the download thread
  ///
  /// @param retry the retries before this attempt, `0` for a regular one
  private void refresh(DownloadSource source, int retry) {
    try {
      download(source);
    } catch (IOException | RuntimeException e) {
      countFailure(source, e);
      boolean retrying = retry < MAX_RETRIES;
      scheduleNext(
          source,
          retrying ? retryBackoff.delayMillis(retry, 0) : regularDelayMillis(),
          retrying ? retry + 1 : 0);
      return;
    } catch (InterruptedException e) {
      // closed, nothing is scheduled any more
      Thread.currentThread().interrupt();
      return;
    }
    scheduleNext(source, regularDelayMillis(), 0);
  }

  /// Schedules the next refresh after an attempt, unless the proxy closed or a reload removed the
  /// source in the meantime, a helper of [#refresh]
  private void scheduleNext(DownloadSource source, long delayMillis, int retry) {
    synchronized (lock) {
      refreshesBySource.computeIfPresent(
          source, (_, _) -> scheduleRefresh(source, delayMillis, retry));
    }
  }

  private ScheduledFuture<?> scheduleRefresh(DownloadSource source, long delayMillis, int retry) {
    return scheduler.schedule(() -> refresh(source, retry), delayMillis, TimeUnit.MILLISECONDS);
  }

  private long regularDelayMillis() {
    return REFRESH_INTERVAL_MILLIS + random.random(REFRESH_JITTER_MILLIS + 1);
  }

  /// Downloads one source, one download at a time, see [#downloadLock]
  private void download(DownloadSource source) throws IOException, InterruptedException {
    synchronized (downloadLock) {
      source.refresh(new DownloadClient(client(), timeout));
    }
  }

  /// Counts a failed download in `sensepitch_download_failures_total` and logs it, for the
  /// callers of [#download], which decide what follows
  private void countFailure(DownloadSource source, Exception e) {
    failures.labelValues(source.name()).inc();
    LOG.warn("Download of " + source.name() + " failed: " + describe(e));
  }

  /// The client, created on the first use
  private HttpClient client() {
    synchronized (lock) {
      if (client == null) {
        client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build();
      }
      return client;
    }
  }

  /// What is logged of a failure: the message of a [DownloadException], of other exceptions only
  /// the class, their message may name the URL with the IPinfo token
  static String describe(Exception e) {
    return e instanceof DownloadException ? e.getMessage() : e.getClass().getName();
  }
}
