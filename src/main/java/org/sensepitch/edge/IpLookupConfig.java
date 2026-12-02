package org.sensepitch.edge;

import lombok.Builder;

/// @param geoIp2 MaxMind GeoIp2 databases for IP lookup
/// @param ipInfo the IPinfo database, configured as a file or downloaded with a token, see
///   [IpInfoConfig]
/// @param knownCrawlers the release directory and admission policy for crawler IP matches.
///   Without these lists, only the User-Agent can qualify a request for crawler bypass. Derived
///   from [ProcessConfig#scratchDirectory()] when it is not set.
/// @author Jens Wilke
@Builder(toBuilder = true)
public record IpLookupConfig(
    GeoIp2Config geoIp2, IpInfoConfig ipInfo, KnownCrawlersConfig knownCrawlers) {

  /// No databases and no lists, the base of the IP lookup derived from a scratch directory
  static final IpLookupConfig EMPTY = builder().build();
}
