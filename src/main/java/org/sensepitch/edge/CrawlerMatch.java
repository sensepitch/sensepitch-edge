package org.sensepitch.edge;

/// How a request was recognized as a [KnownCrawler]: by the address or by one of the ways of
/// [DetectCrawler] to match the `User-Agent`. Its [#label] is the value of the `match` label of
/// [ProxyMetrics#crawlerRequestCounter], of [IpTraitsHandler#CRAWLER_MATCH_HEADER] and of the
/// request log field [SensepitchLogFields#CRAWLER_MATCH].
///
/// @author Jens Wilke
enum CrawlerMatch {
  IP("ip", BypassCheck.REASON_CRAWLER_IP_MATCH),
  UA_EXACT("ua-exact", BypassCheck.REASON_CRAWLER_AGENT_MATCH),
  UA_PREFIX("ua-prefix", BypassCheck.REASON_CRAWLER_PREFIX_AGENT_MATCH),
  UA_FRAGMENT("ua-fragment", BypassCheck.REASON_CRAWLER_FRAGMENT_AGENT_MATCH),
  UA_REGEXP("ua-regexp", BypassCheck.REASON_CRAWLER_REGEXP_AGENT_MATCH);

  /// The value in metrics, headers and the request log
  final String label;

  /// The bypass reason when the match lets the request through, see [BypassCheck#HEADER]
  final String bypassReason;

  CrawlerMatch(String label, String bypassReason) {
    this.label = label;
    this.bypassReason = bypassReason;
  }

  /// The match of a [#label], as a request header holds it
  ///
  /// @throws IllegalArgumentException for an unknown label; the header is set by the edge only
  static CrawlerMatch ofLabel(String label) {
    for (CrawlerMatch match : values()) {
      if (match.label.equals(label)) {
        return match;
      }
    }
    throw new IllegalArgumentException("Unknown crawler match: " + label);
  }
}
