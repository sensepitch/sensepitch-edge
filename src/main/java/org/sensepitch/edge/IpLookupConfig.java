package org.sensepitch.edge;

import lombok.Builder;

/// @param geoIp2 MaxMind GeoIp2 databases for IP lookup
/// @param ipInfoPath IPInfo database for IP lookups, this database contains a combination of ASN
///   and country code. The free IPinfo lite dataset is more accurate than MaxMind Geolite and only
///   one database and lookup is needed. See [IPInfo lite](https://ipinfo.io/dashboard/lite).
///   Derived as `<scratchDirectory>/ipinfo_lite.mmdb` when `ipInfoToken` is set, see
///   [ProcessConfig#scratchDirectory()].
/// @param ipInfoToken the IPinfo access token; with it the edge downloads the IPinfo Lite database
///   into [ProcessConfig#scratchDirectory()] and refreshes it, see [ScratchDownloads]. Needs
///   a scratch directory and automatic downloads, and `ipInfoPath` unset or the derived path.
/// @param knownCrawlers the release directory and admission policy for crawler IP matches.
///   Without these lists, only the User-Agent can qualify a request for crawler bypass. Derived
///   from [ProcessConfig#scratchDirectory()] when it is not set.
/// @author Jens Wilke
@Builder(toBuilder = true)
public record IpLookupConfig(
    GeoIp2Config geoIp2,
    String ipInfoPath,
    SecretConfig ipInfoToken,
    KnownCrawlersConfig knownCrawlers) {

  /// No databases and no lists, the base of the IP lookup derived from a scratch directory
  static final IpLookupConfig EMPTY = builder().build();
}
