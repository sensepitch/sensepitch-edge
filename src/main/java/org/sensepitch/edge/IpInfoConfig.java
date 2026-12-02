package org.sensepitch.edge;

import lombok.Builder;

/// The IPinfo database for IP lookups, which combines ASN and country code. The free IPinfo Lite
/// dataset is more accurate than MaxMind GeoLite and needs only one database and lookup, see
/// [IPinfo Lite](https://ipinfo.io/dashboard/lite).
///
/// ```yaml
/// ipLookup:
///   ipInfo:
///     token:
///       file: /etc/sensepitch-edge/secrets/ipinfo-token
/// ```
///
/// @param path the database file. Derived as `<scratchDirectory>/ipinfo_lite.mmdb` when `token`
///   is set, see [ProcessConfig#scratchDirectory()]; a configured path is read and not
///   downloaded, for data downloaded another way.
/// @param token the IPinfo access token; with it the edge downloads the IPinfo Lite database
///   into [ProcessConfig#scratchDirectory()] and refreshes it, see [ScratchDownloads]. Needs
///   a scratch directory and automatic downloads, and `path` unset or the derived path.
/// @author Jens Wilke
@Builder(toBuilder = true)
public record IpInfoConfig(String path, SecretConfig token) {

  /// Completed by Lombok, which generates everything but [#build()]
  public static class Builder {

    /// @throws IllegalArgumentException if neither `path` nor `token` is set: the block would
    ///   configure no database
    public IpInfoConfig build() {
      if (path == null && token == null) {
        throw new IllegalArgumentException(
            "ipLookup.ipInfo needs a path or a token; to look up no IPinfo database, omit"
                + " ipLookup.ipInfo");
      }
      return new IpInfoConfig(path, token);
    }
  }
}
