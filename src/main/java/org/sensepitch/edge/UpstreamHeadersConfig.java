package org.sensepitch.edge;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import lombok.Builder;

/// Which groups of request headers the edge sends to the upstream, one header per value, all
/// groups on by default. Only the header is switched off: the lookup still runs, the admission
/// and crawler detection still use the values, and the request log keeps its fields. Not
/// switchable are the client address (`X-Forwarded-For`), `X-Forwarded-Proto` and
/// `Sp-Traffic-Type`; the fingerprints are opt-in under [FingerprintConfig]. A client never sets
/// any of these headers, see [StripEdgeHeadersHandler]. A reload applies to the next request.
/// See `doc/design/upstream-headers-draft.md` for the decisions.
///
/// @param location `Sp-Country` and `Sp-Asn`
/// @param crawler the known crawler of the request, by its address or its `User-Agent`:
///   `Sp-Crawler-Vendor`, `Sp-Crawler-List`, `Sp-Crawler-Tier`, `Sp-Crawler-Types` and
///   `Sp-Crawler-Match`
/// @param admission the admission and the protection bypass: `Sp-Admission-Token`,
///   `Sp-Admission-Original-Token`, `Sp-Admission-Revisits` and `Sp-Protection-Bypass`
@Builder(toBuilder = true)
public record UpstreamHeadersConfig(
    UpstreamHeaderGroupConfig location,
    UpstreamHeaderGroupConfig crawler,
    UpstreamHeaderGroupConfig admission) {

  public static final UpstreamHeadersConfig DEFAULT = UpstreamHeadersConfig.builder().build();

  static final List<String> LOCATION_HEADERS =
      List.of(IpTraitsHandler.COUNTRY_HEADER, IpTraitsHandler.ASN_HEADER);

  static final List<String> CRAWLER_HEADERS =
      List.of(
          IpTraitsHandler.CRAWLER_VENDOR_HEADER,
          IpTraitsHandler.CRAWLER_LIST_HEADER,
          IpTraitsHandler.CRAWLER_TIER_HEADER,
          IpTraitsHandler.CRAWLER_TYPES_HEADER,
          IpTraitsHandler.CRAWLER_MATCH_HEADER);

  static final List<String> ADMISSION_HEADERS =
      List.of(
          Deflector.ADMISSION_TOKEN_HEADER,
          Deflector.ADMISSION_ORIGINAL_TOKEN_HEADER,
          Deflector.ADMISSION_REVISITS_HEADER,
          BypassCheck.HEADER);

  public UpstreamHeadersConfig {
    Objects.requireNonNull(location, "upstreamHeaders.location");
    Objects.requireNonNull(crawler, "upstreamHeaders.crawler");
    Objects.requireNonNull(admission, "upstreamHeaders.admission");
  }

  /// Builder with the defaults preset, one instance per group: the YAML dump of the configuration
  /// would show a shared instance as an anchor and its aliases
  public static Builder builder() {
    return new Builder()
        .location(UpstreamHeaderGroupConfig.builder().build())
        .crawler(UpstreamHeaderGroupConfig.builder().build())
        .admission(UpstreamHeaderGroupConfig.builder().build());
  }

  /// The headers of the disabled groups, which [DownstreamHandler] removes from the request it
  /// sends to the upstream. Computed once per configuration, by [SiteSelector].
  ///
  /// @return empty if every group is sent
  List<String> removedHeaders() {
    List<String> removed = new ArrayList<>();
    if (location.disabled()) {
      removed.addAll(LOCATION_HEADERS);
    }
    if (crawler.disabled()) {
      removed.addAll(CRAWLER_HEADERS);
    }
    if (admission.disabled()) {
      removed.addAll(ADMISSION_HEADERS);
    }
    return List.copyOf(removed);
  }
}
