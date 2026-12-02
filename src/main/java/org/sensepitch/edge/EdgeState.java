package org.sensepitch.edge;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/// Everything built from the configuration that a reload replaces: routing, known hosts,
/// certificates and the IP lookup. Immutable, [Proxy] swaps the complete state, and the handlers
/// read the current state once per HTTP request.
///
/// @param config the configuration the state was built from, with map keys injected
/// @param ssl the SSL contexts by SNI host and the loaded certificates, the next state takes over
///   the unchanged contexts
/// @param knownHosts hosts accepted by [SanitizeHostHandler], already filtered
/// @param upstreams the upstreams in use, handed to the next state to take over unchanged ones
/// @param ipLookupFiles the database files of the IP lookup, it is taken over by the next state
///   only if they are unchanged, see [ConfigFiles.Snapshot#unchanged()]
/// @param configId short hash of the masked configuration, logged with each exchange,
///   see [#configId(ProxyConfig)]
/// @param missingDownloads the names of the downloads whose copy was missing when the state was
///   built, so their data is left out and the edge is not ready, see [Proxy#missingDownloads()]
/// @author Jens Wilke
record EdgeState(
    ProxyConfig config,
    SiteSelector siteSelector,
    SslSetup ssl,
    Set<String> knownHosts,
    UnservicedHost unservicedHost,
    IpTraitsLookup ipTraitsLookup,
    ConfigFiles.Snapshot ipLookupFiles,
    UpstreamRegistry upstreams,
    String configId,
    Set<String> missingDownloads) {

  private static final ProxyLogger LOG = ProxyLogger.get(EdgeState.class);

  /// Logged when the IP lookup is built without crawler IP lists, see [#buildIpTraitsLookup]
  static final String NO_CRAWLER_IP_LISTS_WARNING =
      "ipLookup.knownCrawlers is not configured, crawlers are detected by their User-Agent only,"
          + " not by their IP address";

  /// Logged after the name of a [DownloadSource] whose copy is missing, see [#buildIpTraitsLookup]
  static final String NOT_DOWNLOADED_WARNING =
      " is not downloaded yet, the edge serves without it and is not ready until a download"
          + " succeeds";

  /// Length of the config id in hex characters, 64 bits
  static final int CONFIG_ID_LENGTH = 16;

  /// First 64 bits of SHA-256 over the UTF-8 masked configuration YAML, for the request log
  static String configId(ProxyConfig config) {
    byte[] digest = Digests.sha256(Proxy.toYaml(config).getBytes(StandardCharsets.UTF_8));
    return HexFormat.of().formatHex(digest).substring(0, CONFIG_ID_LENGTH);
  }

  /// Builds and validates a complete state. Nothing of the previous state is modified or closed,
  /// so on an exception the previous state can stay active.
  ///
  /// @param previous the active state, or `null` at startup. Unchanged upstreams, SSL contexts
  ///   and an unchanged IP lookup are taken over from it.
  /// @param files reads the referenced files and records them, also those of a taken over IP
  ///   lookup
  /// @param missingDownloads the names of the [DownloadSource]s of `config` without a copy, see
  ///   [ScratchDownloads]; their data is left out
  static EdgeState build(
      ProxyContext ctx,
      ProxyConfig config,
      EdgeState previous,
      ConfigFiles files,
      Set<String> missingDownloads) {
    UpstreamRegistry upstreams =
        new UpstreamRegistry(ctx, previous != null ? previous.upstreams : null);
    SiteSelector siteSelector = new SiteSelector(ctx, config, upstreams, files);
    Set<String> servicedHosts = siteSelector.getServicedHosts();
    SslSetup ssl =
        SslSetup.build(
            config.listen(),
            servicedHosts,
            previous != null ? previous.ssl : null,
            files,
            ctx.quicEnabled());
    UnservicedHostConfig unservicedHostConfig =
        config.unservicedHost() != null
            ? config.unservicedHost()
            : UnservicedHostConfig.builder().build();
    if (unservicedHostConfig.servicedDomains() == null) {
      unservicedHostConfig =
          unservicedHostConfig.toBuilder().servicedDomains(servicedHosts).build();
    }
    UnservicedHost unservicedHost = new UnservicedHost(unservicedHostConfig);
    Set<String> knownHosts = new HashSet<>(servicedHosts);
    if (config.listen().hosts() != null) {
      knownHosts.addAll(config.listen().hosts());
    }
    IpTraitsLookup ipTraitsLookup;
    ConfigFiles.Snapshot ipLookupFiles;
    if (previous != null
        && Objects.equals(previous.config.ipLookup(), config.ipLookup())
        && previous.ipLookupFiles.unchanged()) {
      ipTraitsLookup = previous.ipTraitsLookup;
      ipLookupFiles = previous.ipLookupFiles;
      files.recordAll(ipLookupFiles);
    } else {
      // a component, so the next state can tell whether the databases changed
      ConfigFiles ipFiles = files.component();
      ipTraitsLookup =
          buildIpTraitsLookup(
              config.ipLookup(),
              ctx,
              ipFiles,
              previous != null ? previous.ipTraitsLookup : IpTraitsLookup.NONE,
              missingDownloads);
      ipLookupFiles = ipFiles.snapshot();
    }
    return new EdgeState(
        config,
        siteSelector,
        ssl,
        SanitizeHostHandler.filterKnownHosts(knownHosts),
        unservicedHost,
        ipTraitsLookup,
        ipLookupFiles,
        upstreams,
        configId(config),
        Set.copyOf(missingDownloads));
  }

  /// Builds the IP lookup of a new state. Configured lists of the Sensepitch Known Crawlers
  /// release are read again, they may have changed; a failed read is counted in
  /// [ProxyMetrics#knownCrawlersRejectedCounter]. Without them no address is a crawler; that is
  /// logged as a warning when it starts, not again on a reload whose `previous` has no lists
  /// either.
  ///
  /// A downloaded copy that is missing is left out with a warning, see [#build].
  ///
  /// @param previous the lookup of the active state, [IpTraitsLookup#NONE] at startup
  /// @param missingDownloads see [#build]
  /// @throws RuntimeException if a database or the configured crawler lists cannot be read
  private static IpTraitsLookup buildIpTraitsLookup(
      IpLookupConfig cfg,
      ProxyContext ctx,
      ConfigFiles files,
      IpTraitsLookup previous,
      Set<String> missingDownloads) {
    if (cfg == null) {
      return IpTraitsLookup.NONE;
    }
    ProxyMetrics metrics = ctx.metrics();
    try {
      KnownCrawlerIpLookup knownCrawlerIpLookup;
      if (cfg.knownCrawlers() != null) {
        knownCrawlerIpLookup =
            readKnownCrawlers(cfg.knownCrawlers(), missingDownloads, metrics, files);
      } else {
        if (!(previous instanceof CombinedIpTraitsLookup combined
            && combined.knownCrawlerIpLookup() == KnownCrawlerIpLookup.EMPTY)) {
          LOG.warn(NO_CRAWLER_IP_LISTS_WARNING);
        }
        knownCrawlerIpLookup = KnownCrawlerIpLookup.EMPTY;
      }
      if (missingDownloads.contains(IpInfoDownload.SOURCE)) {
        LOG.warn(IpInfoDownload.SOURCE + NOT_DOWNLOADED_WARNING);
        // recorded, so the database renamed into place later reloads
        files.recordOptional(Path.of(cfg.ipInfo().path()));
        cfg = cfg.toBuilder().ipInfo(null).build();
      }
      return CombinedIpTraitsLookup.create(cfg, metrics, files, knownCrawlerIpLookup);
    } catch (IOException e) {
      throw new RuntimeException(e);
    }
  }

  /// Reads the configured known crawler lists for [#buildIpTraitsLookup] and counts a failure.
  /// A downloaded release may be missing, its first download failed, see [ScratchDownloads]:
  /// then no address is a crawler, which is logged as a warning.
  private static KnownCrawlerIpLookup readKnownCrawlers(
      KnownCrawlersConfig cfg,
      Set<String> missingDownloads,
      ProxyMetrics metrics,
      ConfigFiles files)
      throws IOException {
    try {
      if (missingDownloads.contains(KnownCrawlersDownload.SOURCE)) {
        LOG.warn(KnownCrawlersDownload.SOURCE + NOT_DOWNLOADED_WARNING);
        // the listing is recorded, so the zips renamed into place later reload
        return ReleasedListsKnownCrawlerIpLookup.readDownloaded(Path.of(cfg.directory()), files);
      }
      return ReleasedListsKnownCrawlerIpLookup.read(cfg, files);
    } catch (IOException e) {
      metrics.knownCrawlersRejectedCounter.inc();
      throw e;
    }
  }

  /// How long a replaced IP lookup stays open after the swap. A connection whose pipeline was
  /// built from the old state holds the old lookup and queries it in `channelActive`, see
  /// [IpTraitsHandler]. That happens right after the pipeline is built, so a few seconds cover
  /// it with a wide margin; the delay only postpones releasing the database readers, which is why
  /// it is a constant and no configuration key.
  static final long REPLACED_IP_LOOKUP_CLOSE_DELAY_MILLIS = 5_000;

  /// Releases what the next state did not take over. Called after the swap. A replaced IP lookup
  /// is closed after [#REPLACED_IP_LOOKUP_CLOSE_DELAY_MILLIS], so connections accepted just before
  /// the swap still get their traits. A close still pending when the proxy shuts down is dropped
  /// with the scheduler's tasks; the readers are then released when the process ends.
  ///
  /// @param scheduler runs the delayed close, the event loop group in production
  void closeReplacedBy(EdgeState next, ScheduledExecutorService scheduler) {
    next.upstreams.closeUnusedFrom(upstreams);
    if (next.ipTraitsLookup != ipTraitsLookup && ipTraitsLookup instanceof AutoCloseable c) {
      scheduler.schedule(
          () -> closeReplacedIpLookup(c),
          REPLACED_IP_LOOKUP_CLOSE_DELAY_MILLIS,
          TimeUnit.MILLISECONDS);
    }
  }

  /// The delayed close of [#closeReplacedBy], logs a failure so a reader left open is visible
  private static void closeReplacedIpLookup(AutoCloseable lookup) {
    try {
      lookup.close();
    } catch (Exception e) {
      LOG.error("Closing IP lookup failed", e);
    }
  }
}
