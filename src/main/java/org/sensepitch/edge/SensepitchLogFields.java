package org.sensepitch.edge;

/// Names of the request log fields Sensepitch adds, below `sensepitch.`, for data the
/// OpenTelemetry semantic conventions have no attribute for. The standard names are in
/// [OtelLogFields].
///
/// @author Jens Wilke
public final class SensepitchLogFields {

  private SensepitchLogFields() {}

  /// Value of [OtelLogFields#EVENT_NAME] identifying a request log record
  public static final String EVENT_NAME_VALUE = "sensepitch.request";

  /// How the request ended for the client, see [RequestOutcome]
  public static final String REQUEST_OUTCOME = "sensepitch.request.outcome";

  /// Who produced the response, see [ResponseSource]
  public static final String RESPONSE_SOURCE = "sensepitch.response.source";

  /// Status of the upstream response when the logged response differs from it: the status
  /// replaced by a fallback page, or the upstream status of an aborted delivery
  public static final String UPSTREAM_STATUS = "sensepitch.upstream.status";

  /// Short hash of the masked configuration active when the request started, the same on
  /// every node with the same masked configuration and edge version
  public static final String CONFIG_ID = "sensepitch.config.id";

  /// Outcome of the deflector protection, the same values as the label of
  /// `sensepitch_deflector_requests_total`
  public static final String PROTECTION_OUTCOME = "sensepitch.protection.outcome";

  /// Short id of the connection, groups the requests of a keep-alive connection
  public static final String CONNECTION_ID = "sensepitch.connection.id";

  /// Number of requests before this one on the same connection
  public static final String CONNECTION_REQUEST_COUNT = "sensepitch.connection.request_count";

  /// Name of the upstream selected for the request in the configuration, e.g.
  /// `upstreams.backend` or `sites.example.com.paths./api/*.upstream`, or of the static response,
  /// e.g. `sites.example.com.response`. Absent when the edge answered itself. OpenTelemetry has no
  /// attribute for the upstream of a proxy.
  public static final String UPSTREAM_NAME = "sensepitch.upstream.name";

  /// Configured target of the selected upstream, `host:port`
  public static final String UPSTREAM_TARGET = "sensepitch.upstream.target";

  /// Vendor of the known crawler of the request: the crawler of the client address, see
  /// `IpTraits.crawler()`, or the `User-Agent` entry that decided, see [DetectCrawler]
  public static final String CRAWLER_VENDOR = "sensepitch.crawler.vendor";

  /// List name of the known crawler of the request
  public static final String CRAWLER_LIST = "sensepitch.crawler.list";

  /// Tier of the known crawler of the request, a number
  public static final String CRAWLER_TIER = "sensepitch.crawler.tier";

  /// Types of the known crawler of the request, a string array
  public static final String CRAWLER_TYPES = "sensepitch.crawler.types";

  /// How the known crawler of the request was recognized, see `CrawlerMatch`
  public static final String CRAWLER_MATCH = "sensepitch.crawler.match";

  /// Autonomous system number of the client address, OpenTelemetry has no attribute for it
  public static final String CLIENT_ASN = "sensepitch.client.asn";

  /// JA4 TLS fingerprint, the conventions only define JA3
  public static final String TLS_CLIENT_JA4 = "sensepitch.tls.client.ja4";

  /// HTTP header fingerprint of the request, see [Sp1Fingerprint]
  public static final String REQUEST_FINGERPRINT_SP1 = "sensepitch.request.fingerprint.sp1";

  /// Admission token of the protection: the token of a valid admission cookie, or the token issued
  /// for an accepted challenge answer
  public static final String ADMISSION_TOKEN = "sensepitch.protection.admission_token";

  /// Original admission token of the verified `admission0` history: the admission whose expiry
  /// started the history, see [Deflector#ADMISSION_ORIGINAL_TOKEN_HEADER]
  public static final String ADMISSION_ORIGINAL_TOKEN =
      "sensepitch.protection.admission_original_token";

  /// Revisit count of the verified `admission0` history, how many admissions expired since the
  /// original one was issued, see [Deflector#ADMISSION_REVISITS_HEADER]
  public static final String ADMISSION_REVISITS = "sensepitch.protection.admission_revisits";

  /// Milliseconds from issuing the challenge page to the request of its stylesheet or script, a
  /// round trip of a new client, see [Deflector#CHALLENGE_DELAY_HEADER]
  public static final String CHALLENGE_DELAY_MS = "sensepitch.protection.challenge_delay_ms";

  /// Reason the protection was bypassed, set by [BypassCheck#setBypassReason], e.g.
  /// [BypassCheck#REASON_CONFIG_URI_MATCH]
  public static final String BYPASS = "sensepitch.protection.bypass";

  /// Whether the request is human or bot traffic, see [Deflector#TRAFFIC_TYPE_HEADER]
  public static final String TRAFFIC_TYPE = "sensepitch.traffic.type";

  /// Whether a cookie header was sent, its content is not logged
  public static final String REQUEST_COOKIE_PRESENT = "sensepitch.request.cookie_present";

  /// Names of the request headers in the order and spelling the client sent them, they identify a
  /// client software without personal data, see [RequestLogInfo#clientHeaderNames()]
  public static final String REQUEST_HEADER_NAMES = "sensepitch.request.header_names";

  /// Request headers of a sample of requests, `Name: value` in the order received, for studying
  /// client fingerprints. Secrets and headers the edge adds are left out, see
  /// [FingerprintConfig#sampleHeadersInterval()]
  public static final String REQUEST_SAMPLE_HEADERS = "sensepitch.request.sample_headers";

  /// Durations in nanoseconds, OpenTelemetry defines durations as metrics only, see
  /// [RequestLogInfo#receiveDurationNanos()]
  public static final String DURATION_RECEIVE_NS = "sensepitch.duration.receive_ns";

  /// See [RequestLogInfo#responseTimeNanos()]
  public static final String DURATION_RESPONSE_NS = "sensepitch.duration.response_ns";

  /// See [RequestLogInfo#totalDurationNanos()]
  public static final String DURATION_TOTAL_NS = "sensepitch.duration.total_ns";
}
