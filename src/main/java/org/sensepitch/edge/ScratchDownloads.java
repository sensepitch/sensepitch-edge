package org.sensepitch.edge;

import io.prometheus.metrics.core.metrics.Counter;
import io.prometheus.metrics.core.metrics.Gauge;
import io.prometheus.metrics.model.registry.Collector;
import io.prometheus.metrics.model.snapshots.Unit;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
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
///   see [#downloadMissing(List)], on the calling thread. If that fails, the configuration is
///   built without the data and the edge is not ready until the copy arrives, see [EdgeState];
///   the refresh retries it soon. A copy in place is used, so a restart needs no network.
/// - Refresh: once the configuration is active, [#refreshPeriodically(List)] schedules each source
///   on the download thread, every 11 hours ([#REFRESH_INTERVAL_MILLIS]) plus a random delay of
///   up to one hour ([#REFRESH_JITTER_MILLIS]) after the last successful check, so the instances
///   of a fleet do not download at the same moment. The time of that check is kept in a
///   [DownloadState] next to the copy, so the schedule survives a restart; without one, or when
///   overdue, the first refresh comes within the jitter. A reload keeps the schedule of an equal
///   source, cancels a removed one.
/// - Failure: the copy in place stays; a retry follows with a [Backoff] from 60 seconds
///   ([#RETRY_INITIAL_MILLIS]) up to one hour ([#RETRY_MAX_MILLIS]), at most [#MAX_RETRIES] in a
///   row, then the regular interval. A source without a copy keeps retrying at the cap of the
///   backoff, the edge is not ready without it. Each failure is counted in
///   `sensepitch_download_failures_total{source}` and logged with the source and the HTTP
///   status, the reason of the rejection or the exception class, never the URL.
/// - Success: every successful attempt sets `sensepitch_download_last_check_timestamp_seconds`,
///   whether it found a new copy or a current one, so a stalled refresh shows as an old check;
///   a new copy also sets `sensepitch_download_last_update_timestamp_seconds`, the age of the
///   data in use. Both are restored from the [DownloadState] at the start. A new copy is logged
///   at `INFO`, a current one at `DEBUG`; the first refresh of a source is logged at `INFO` when
///   it is scheduled.
///
/// A new copy is renamed into place; [ConfigFileWatcher] notices it and reloads, and the listener
/// of the proxy reloads when the active configuration lacked the copy, also without a watcher.
/// Downloads run one at a time, a download on the calling thread waits for one on the download
/// thread.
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

  /// Logged with the source when a new copy was renamed into place
  static final String NEW_COPY = "New copy downloaded: ";

  /// Logged with the source when the copy in place is current
  static final String COPY_CURRENT = "Copy is current: ";

  /// Logged with the source and the delay when the first refresh of a source is scheduled
  static final String REFRESH_SCHEDULED = "Refresh scheduled: ";

  /// Logged with the source and the reason when its [DownloadState] cannot be read
  static final String STATE_UNREADABLE =
      "Download state unreadable, refreshing within the jitter: ";

  /// Logged with the source and the exception when its [DownloadState] cannot be written
  static final String STATE_NOT_WRITTEN = "Download state not written: ";

  /// Ends the name of the [DownloadSource#stateFile()], after the name of the source
  static final String STATE_SUFFIX = ".state.json";

  static final String SOURCE_LABEL = "source";

  static final String FAILURES_METRIC = "sensepitch_download_failures";

  static final String LAST_CHECK_METRIC = "sensepitch_download_last_check_timestamp_seconds";

  static final String LAST_UPDATE_METRIC = "sensepitch_download_last_update_timestamp_seconds";

  private final ScheduledExecutorService scheduler;
  private final RandomNumberProvider random;
  private final Backoff retryBackoff;
  private final Duration timeout;
  private final Clock clock;
  private final Consumer<DownloadSource> newCopyListener;

  private final Counter failures =
      Counter.builder()
          .name(FAILURES_METRIC)
          .help("Failed downloads into the scratch directory by source, the active copy stays")
          .labelNames(SOURCE_LABEL)
          .build();

  private final Gauge lastCheck =
      Gauge.builder()
          .name(LAST_CHECK_METRIC)
          .help("Time of the last successful download attempt by source, new or current copy")
          .labelNames(SOURCE_LABEL)
          .build();

  private final Gauge lastUpdate =
      Gauge.builder()
          .name(LAST_UPDATE_METRIC)
          .help("Time a new copy was last renamed into place by source")
          .labelNames(SOURCE_LABEL)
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
  /// requests bounded by [#DOWNLOAD_TIMEOUT], the system clock for the time stamps
  ///
  /// @param newCopyListener see [#ScratchDownloads]
  static ScratchDownloads create(Consumer<DownloadSource> newCopyListener) {
    return new ScratchDownloads(
        Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name(THREAD_NAME).daemon().factory()),
        RandomNumberProvider.THREAD_LOCAL,
        DOWNLOAD_TIMEOUT,
        Clock.systemUTC(),
        newCopyListener);
  }

  /// @param scheduler runs the refreshes, one thread; tests pass a simulated clock, see `FakeTime`
  /// @param random the jitter of the interval and of the retries
  /// @param timeout bound of one request, see [DownloadClient]
  /// @param clock the time stamps of the gauges and the [DownloadState], the clock of `scheduler`
  ///   in tests
  /// @param newCopyListener called on the download thread after a refresh renamed a new copy into
  ///   place, without a lock of this class held, so the proxy can read a copy it lacks; not by
  ///   [#downloadMissing], whose caller builds the configuration afterwards
  ScratchDownloads(
      ScheduledExecutorService scheduler,
      RandomNumberProvider random,
      Duration timeout,
      Clock clock,
      Consumer<DownloadSource> newCopyListener) {
    this.scheduler = scheduler;
    this.random = random;
    this.timeout = timeout;
    this.clock = clock;
    this.newCopyListener = newCopyListener;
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
        refreshesBySource.computeIfAbsent(source, _ -> scheduleFirstRefresh(source));
      }
    }
  }

  /// Schedules the first refresh of a new source and logs when it comes, a helper of
  /// [#refreshPeriodically], so the log shows that a source is refreshed at all
  private ScheduledFuture<?> scheduleFirstRefresh(DownloadSource source) {
    boolean present = source.present();
    long delayMillis =
        present
            ? restoreState(source) + random.random(REFRESH_JITTER_MILLIS + 1)
            : retryBackoff.delayMillis(0, 0);
    LOG.info(
        REFRESH_SCHEDULED
            + source.name()
            + " in "
            + Duration.ofSeconds(TimeUnit.MILLISECONDS.toSeconds(delayMillis))
            + ", then every "
            + Duration.ofMillis(REFRESH_INTERVAL_MILLIS)
            + " plus up to "
            + Duration.ofMillis(REFRESH_JITTER_MILLIS));
    return scheduleRefresh(source, delayMillis, present ? 0 : 1);
  }

  /// Sets the gauges from the [DownloadState] of a source with a copy, so they survive a restart,
  /// a helper of [#scheduleFirstRefresh]
  ///
  /// @return the delay until the regular refresh after the stored check, before the jitter:
  ///   `0` without a state or when overdue, at most [#REFRESH_INTERVAL_MILLIS] for a check in
  ///   the future
  private long restoreState(DownloadSource source) {
    Optional<DownloadState> state;
    try {
      state = DownloadState.read(source.stateFile());
    } catch (IOException | RuntimeException e) {
      LOG.warn(STATE_UNREADABLE + source.name() + ": " + e.getMessage());
      return 0;
    }
    if (state.isEmpty()) {
      return 0;
    }
    DownloadState restored = state.get();
    lastCheck.labelValues(source.name()).set(seconds(restored.lastCheck()));
    if (restored.lastUpdate() != null) {
      lastUpdate.labelValues(source.name()).set(seconds(restored.lastUpdate()));
    }
    long dueMillis = restored.lastCheck().toEpochMilli() + REFRESH_INTERVAL_MILLIS - clock.millis();
    return Math.clamp(dueMillis, 0, REFRESH_INTERVAL_MILLIS);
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
    consumer.accept(lastCheck);
    consumer.accept(lastUpdate);
  }

  // the refresh on the download thread

  /// Refreshes a source and schedules its next refresh, on the download thread
  ///
  /// @param retry the retries before this attempt, `0` for a regular one
  private void refresh(DownloadSource source, int retry) {
    boolean updated;
    try {
      updated = download(source);
    } catch (IOException | RuntimeException e) {
      countFailure(source, e);
      // without a copy the edge is not ready, so it keeps retrying at the cap of the backoff
      boolean retrying = retry < MAX_RETRIES || !source.present();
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
    // outside the download lock: the listener may reload, which holds the lock of the proxy and
    // may wait for the download lock in downloadMissing
    if (updated) {
      newCopyListener.accept(source);
    }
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

  /// Downloads one source, one download at a time, see [#downloadLock], and records the success
  /// in the log, the gauges and the [DownloadState]
  ///
  /// @return `true` if a new copy was renamed into place
  private boolean download(DownloadSource source) throws IOException, InterruptedException {
    synchronized (downloadLock) {
      boolean updated = source.refresh(new DownloadClient(client(), timeout));
      Instant now = clock.instant();
      lastCheck.labelValues(source.name()).set(seconds(now));
      if (updated) {
        lastUpdate.labelValues(source.name()).set(seconds(now));
        LOG.info(NEW_COPY + source.name());
      } else {
        LOG.log(
            LogInfo.builder()
                .level(System.Logger.Level.DEBUG)
                .message(COPY_CURRENT + source.name())
                .build());
      }
      writeState(source, now, updated);
      return updated;
    }
  }

  /// Stores the times of a successful attempt, for [#restoreState] after a restart, a helper of
  /// [#download]. A failure is logged only: the download succeeded, a restart without the state
  /// refreshes within the jitter.
  private void writeState(DownloadSource source, Instant now, boolean updated) {
    try {
      new DownloadState(now, updated ? now : previousUpdate(source)).write(source.stateFile());
    } catch (IOException | RuntimeException e) {
      LOG.warn(STATE_NOT_WRITTEN + source.name() + ": " + e);
    }
  }

  /// The update time a current copy keeps, a helper of [#writeState]
  ///
  /// @return `null` without a readable state, which was logged when it was restored; the state
  ///   written replaces it
  private static Instant previousUpdate(DownloadSource source) {
    try {
      return DownloadState.read(source.stateFile()).map(DownloadState::lastUpdate).orElse(null);
    } catch (IOException | RuntimeException e) {
      return null;
    }
  }

  /// A time stamp as the gauges record it, seconds since the epoch
  private static double seconds(Instant instant) {
    return Unit.millisToSeconds(instant.toEpochMilli());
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
