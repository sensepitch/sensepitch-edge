package org.sensepitch.edge;

import java.nio.file.Path;
import java.util.Map;
import lombok.Builder;

/// @param admin admin HTTP endpoint, not started if absent, see [AdminServer]
/// @param upstream default upstream for sites without an upstream of their own
/// @param upstreams named upstreams, referenced via [UpstreamConfig#ref()]
/// @param requestLog request log destinations and format, see [RequestLogConfig]. Always set in a
///   built record, with the derived [RequestLogConfig#drainTimeoutMillis()].
/// @param traceContext handling of the W3C trace context, see [TraceContextConfig]
/// @param fingerprint client fingerprints and header samples, see [FingerprintConfig]. Always
///   set in a built record.
/// @param upstreamHeaders which groups of request headers are sent to the upstream, see
///   [UpstreamHeadersConfig]. Always set in a built record.
/// @param process settings of the edge process: the scratch directory and the shutdown, see
///   [ProcessConfig]. Always set in a built record.
/// @author Jens Wilke
@Builder(toBuilder = true)
public record ProxyConfig(
    MetricsConfig metrics,
    AdminConfig admin,
    ListenConfig listen,
    UnservicedHostConfig unservicedHost,
    IpLookupConfig ipLookup,
    FingerprintConfig fingerprint,
    UpstreamHeadersConfig upstreamHeaders,
    FallbackConfig fallback,
    UpstreamConfig upstream,
    Map<String, UpstreamConfig> upstreams,
    ProtectionConfig protection,
    RequestLogConfig requestLog,
    TraceContextConfig traceContext,
    Map<String, SiteConfig> sites,
    ProcessConfig process) {

  /// Builder with the defaults preset, without a scratch directory, e.g. for tests; the derived
  /// values are set by [Builder#build()]
  public static Builder builder() {
    return new Builder().process(ProcessConfig.builder().build());
  }

  /// Builder with the defaults preset, the scratch directory from the environment, see
  /// [ProcessConfig#builder(ProxyEnvironment)]; the configuration loaders prefer it, so an
  /// omitted `process` block gets the default too
  public static Builder builder(ProxyEnvironment environment) {
    return new Builder().process(ProcessConfig.builder(environment).build());
  }

  /// Rejects a shutdown budget the shutdown cannot keep. Called by the [Proxy] on start and
  /// reload, so an invalid budget is rejected before anything is allocated.
  ///
  /// @throws IllegalArgumentException if a timeout is not positive, the accept grace is negative,
  ///   the drain timeout exceeds the shutdown timeout, or the accept grace leaves less than the
  ///   reserved log time
  void checkShutdownBudget() {
    long total = process.shutdown().timeoutMillis();
    long acceptGrace = process.shutdown().acceptGraceMillis();
    long drain = requestLog.drainTimeoutMillis();
    if (total <= 0) {
      throw new IllegalArgumentException("process.shutdown.timeoutMillis must be positive");
    }
    if (drain <= 0) {
      throw new IllegalArgumentException("requestLog.drainTimeoutMillis must be positive");
    }
    if (acceptGrace < 0) {
      throw new IllegalArgumentException("process.shutdown.acceptGraceMillis must not be negative");
    }
    if (drain > total) {
      throw new IllegalArgumentException(
          "requestLog.drainTimeoutMillis "
              + drain
              + " exceeds process.shutdown.timeoutMillis "
              + total);
    }
    // subtract instead of adding the two configured values, which could overflow
    if (acceptGrace > total - drain) {
      throw new IllegalArgumentException(
          "process.shutdown.acceptGraceMillis plus requestLog.drainTimeoutMillis exceeds"
              + " process.shutdown.timeoutMillis "
              + total);
    }
  }

  /// Completed by Lombok, which generates everything but [#build()]
  public static class Builder {

    /// Builds the record with the derived defaults: an omitted
    /// [RequestLogConfig#drainTimeoutMillis()] is a third of the shutdown timeout, at least 1 ms,
    /// so a short shutdown timeout does not end up with a drain timeout of zero. It crosses
    /// records, so it is set here and not by the [RequestLogConfig.Builder]. The paths of the
    /// downloads into [ProcessConfig#scratchDirectory()] are set in `ipLookup`, see
    /// [#ipLookupWithDownloads()].
    ///
    /// @throws IllegalArgumentException if [IpInfoConfig#token()] is set without downloads, or
    ///   with a `path` other than the derived one: the token would download nothing
    public ProxyConfig build() {
      RequestLogConfig log = requestLog != null ? requestLog : RequestLogConfig.DEFAULT;
      FingerprintConfig fingerprints =
          fingerprint != null ? fingerprint : FingerprintConfig.DEFAULT;
      UpstreamHeadersConfig headers =
          upstreamHeaders != null ? upstreamHeaders : UpstreamHeadersConfig.DEFAULT;
      if (log.drainTimeoutMillis() == null) {
        long shutdownTimeoutMillis = process.shutdown().timeoutMillis();
        log = log.toBuilder().drainTimeoutMillis(Math.max(1, shutdownTimeoutMillis / 3)).build();
      }
      return new ProxyConfig(
          metrics,
          admin,
          listen,
          unservicedHost,
          ipLookupWithDownloads(),
          fingerprints,
          headers,
          fallback,
          upstream,
          upstreams,
          protection,
          log,
          traceContext,
          sites,
          process);
    }

    /// The IP lookup with the destinations of the downloads, for [#build()]: the known crawler
    /// directory unless one is configured, the IPinfo database with a token. So the IP lookup
    /// reads the downloaded copies like configured files, and the dumped configuration loads
    /// again to the same record.
    private IpLookupConfig ipLookupWithDownloads() {
      Path scratch = ScratchDownloads.downloadDirectory(process);
      if (scratch == null) {
        if (ipLookup != null && ipLookup.ipInfo() != null && ipLookup.ipInfo().token() != null) {
          throw new IllegalArgumentException(
              "ipLookup.ipInfo.token needs process.scratchDirectory, the destination of the"
                  + " download, and automatic downloads");
        }
        return ipLookup;
      }
      IpLookupConfig given = ipLookup != null ? ipLookup : IpLookupConfig.EMPTY;
      IpLookupConfig.Builder completed = given.toBuilder();
      if (given.knownCrawlers() == null) {
        completed.knownCrawlers(
            KnownCrawlersConfig.builder()
                .directory(KnownCrawlersDownload.directory(scratch).toString())
                .build());
      }
      IpInfoConfig ipInfo = given.ipInfo();
      if (ipInfo != null && ipInfo.token() != null) {
        String derived = IpInfoDownload.file(scratch).toString();
        if (ipInfo.path() != null && !ipInfo.path().equals(derived)) {
          throw new IllegalArgumentException(
              "ipLookup.ipInfo.token downloads to "
                  + derived
                  + ", remove ipLookup.ipInfo.path or the token");
        }
        completed.ipInfo(ipInfo.toBuilder().path(derived).build());
      }
      return completed.build();
    }
  }
}
