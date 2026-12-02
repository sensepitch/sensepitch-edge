package org.sensepitch.edge;

import lombok.Builder;

/// Settings of the edge process itself, not of the traffic it serves: its local resources and
/// its lifetime.
///
/// ```yaml
/// process:
///   scratchDirectory: /var/lib/sensepitch
///   shutdown:
///     timeoutMillis: 10000
/// ```
///
/// Has no `DEFAULT` instance: the configuration loaders start from
/// [#builder(ProxyEnvironment)], which presets the default scratch directory of the host.
///
/// @param scratchDirectory a writable directory the edge downloads data into and refreshes it
///   there, see [ScratchDownloads]: the Sensepitch Known Crawlers release when
///   `ipLookup.knownCrawlers` is not set, into `<scratchDirectory>/known-crawlers`, and the
///   IPinfo Lite database when [IpLookupConfig#ipInfoToken()] is set, to
///   `<scratchDirectory>/ipinfo_lite.mmdb`. A built [ProxyConfig] has these paths set in
///   `ipLookup`. Defaults to [ProxyEnvironment#defaultScratchDirectory()],
///   `$HOME/.cache/sensepitch` if it is writable; then a failed first download of the crawler
///   release does not fail the start, see [ScratchDownloads]. Without a directory nothing is
///   downloaded.
/// @param disableAutomaticDownloads nothing is downloaded, also with a scratch directory; the
///   data has to be configured as files, e.g. `ipLookup.knownCrawlers.directory`
/// @param shutdown the graceful shutdown, see [ShutdownConfig]; always set in a built record
/// @author Jens Wilke
@Builder(toBuilder = true)
public record ProcessConfig(
    String scratchDirectory, boolean disableAutomaticDownloads, ShutdownConfig shutdown) {

  /// Builder with the defaults preset, without a scratch directory, e.g. for tests
  public static Builder builder() {
    return new Builder().shutdown(ShutdownConfig.DEFAULT);
  }

  /// Builder with the defaults preset, the scratch directory from the environment
  public static Builder builder(ProxyEnvironment environment) {
    return builder().scratchDirectory(environment.defaultScratchDirectory());
  }
}
