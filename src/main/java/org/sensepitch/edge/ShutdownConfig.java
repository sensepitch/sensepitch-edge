package org.sensepitch.edge;

import lombok.Builder;

/// The graceful shutdown of the edge, e.g. after `SIGTERM`, see [Proxy#shutdown()]. Both values
/// are read at shutdown, so a reload changes them; [ProxyConfig#checkShutdownBudget()] checks them
/// with the request log's share.
///
/// ```yaml
/// process:
///   shutdown:
///     timeoutMillis: 10000
///     acceptGraceMillis: 2000
/// ```
///
/// @param timeoutMillis upper limit of the time a shutdown takes. The shutdown first keeps
///   accepting for `acceptGraceMillis`, then stops accepting connections, waits for the requests
///   in flight, then sends the request log, and ends as soon as all is done. The last part,
///   [RequestLogConfig#drainTimeoutMillis()], is reserved for sending the log. Defaults to
///   {@value #DEFAULT_TIMEOUT_MILLIS}, must be positive.
/// @param acceptGraceMillis time the proxy keeps accepting and serving connections after the
///   shutdown started and readiness became false (`/readyz` answers `503`), before the listener
///   closes. It gives endpoint updates and load balancer probes time to notice. Default `0`, the
///   listener closes at once. Part of `timeoutMillis`: together with the reserved request log
///   time it must fit into it.
/// @author Jens Wilke
@Builder(toBuilder = true)
public record ShutdownConfig(long timeoutMillis, long acceptGraceMillis) {

  public static final long DEFAULT_TIMEOUT_MILLIS = 5_000;

  public static final ShutdownConfig DEFAULT = builder().build();

  /// Builder with the defaults preset
  public static Builder builder() {
    return new Builder().timeoutMillis(DEFAULT_TIMEOUT_MILLIS);
  }
}
