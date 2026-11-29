package org.sensepitch.edge;

import lombok.Builder;

/// @param geoIp2 MaxMind GeoIp2 databases for IP lookup
/// @param ipInfoPath IPInfo database for IP lookups, this database contains a combination of ASN
///   and country code. The free IPinfo lite dataset is more accurate than MaxMind Geolite and only
///   one database and lookup is needed. See [IPInfo lite](https://ipinfo.io/dashboard/lite).
/// @param knownCrawlers the release directory and admission policy for crawler IP matches.
///   Without these lists, only the User-Agent can qualify a request for crawler bypass.
/// @author Jens Wilke
@Builder(toBuilder = true)
public record IpLookupConfig(
    GeoIp2Config geoIp2, String ipInfoPath, KnownCrawlersConfig knownCrawlers) {}
