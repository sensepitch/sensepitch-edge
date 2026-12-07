package org.sensepitch.edge;

import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import java.net.InetAddress;
import java.util.List;

/// Data of one completed request, passed to a [RequestLogger].
///
/// The interface exposes only what the request log needs, not the Netty channel, so request
/// loggers stay independent of the transport and a wrapper can alter single values, see
/// [AnonymizedClientRequestLogInfo].
///
/// @author Jens Wilke
public interface RequestLogInfo {

  /// Used as a mock when the request was not received or was malformed
  HttpVersion NIL_VERSION = new HttpVersion("NIL", 0, 0, false);

  /// The version of a request received over HTTP/3. Netty's HTTP/3 codec presents the request as
  /// HTTP/1.1, the version it is sent upstream with, so the request log takes this one from the
  /// connection, see [RequestLoggingHandler#protocolVersion()]. The minor version `0` is how
  /// `HttpVersion` spells `HTTP/3`.
  HttpVersion HTTP_3 = new HttpVersion("HTTP", 3, 0, false);

  /// Used as a mock when the request was not received or was malformed
  HttpMethod NIL_METHOD = new HttpMethod("NIL");

  /// Address of the client, `null` if the connection has no IP remote address, e.g. in tests.
  InetAddress clientAddress();

  /// Port of the client, `0` if unknown
  int clientPort();

  /// Local port the request was received on, `0` if unknown
  int serverPort();

  /// Name of the upstream selected for the request, see [Upstream#name()]
  ///
  /// @return the name, or `null` if no upstream was selected, e.g. the edge answered itself
  String upstreamName();

  /// Target of the upstream selected for the request, see [Upstream#target()]
  ///
  /// @return `host:port`, or `null` if no upstream was selected or it has no target
  String upstreamTarget();

  /// How the exchange ended for the client, never `null`
  RequestOutcome outcome();

  /// Who produced the response, `null` if none was written, e.g. the client left while waiting
  ResponseSource responseSource();

  /// Status of the upstream response when the logged response differs from it: the status
  /// replaced by a fallback page, or the upstream status of a response whose delivery to the
  /// client was aborted. `0` when no upstream status applies, see [ResponseSource#FALLBACK] and
  /// [RequestOutcome#CLIENT_ABORTED]
  int upstreamStatus();

  /// The matched route: the path pattern of the routing, e.g. `/api/*`, or the `uri` pattern of
  /// the site for its default route, see [SiteSelector]
  ///
  /// @return the route, or `null` if no site matched
  String route();

  /// Short hash of the masked configuration active when the request started, see
  /// [EdgeState#configId(ProxyConfig)]
  ///
  /// @return the id, or `null` if not known, e.g. in tests
  String configId();

  /// Outcome of the deflector protection, the label values of
  /// `sensepitch_deflector_requests_total`, e.g. `challenge_sent`
  ///
  /// @return the outcome, or `null` if no deflector handled the request
  String protectionOutcome();

  /// Negotiated TLS protocol as reported by the JDK, e.g. `TLSv1.3`. Never `null`: only
  /// encrypted connections reach the request pipeline, see [Proxy#addHttpHandlers(ChannelPipeline)].
  String tlsProtocol();

  /// Negotiated TLS cipher suite, IANA name, e.g. `TLS_AES_128_GCM_SHA256`, never `null`
  String tlsCipher();

  /// Short id of the connection, unique within this proxy instance
  String connectionId();

  /// Number of requests before this one on the same connection, `0` for the first request
  int connectionRequestCount();

  /// Id of the request in the form `connection/count`, used by the plain text format
  default String requestId() {
    return connectionId() + "/" + connectionRequestCount();
  }

  /// W3C trace id of the request, 32 lowercase hex characters, or `null` if not assigned
  ///
  /// @see TraceContext
  String traceId();

  /// W3C span id the edge assigned to the request, 16 lowercase hex characters, or `null` if not
  /// assigned. This is the standard request id, it is sent to upstream in the `traceparent` header.
  String spanId();

  /// W3C trace flags of the request, e.g. `01` for sampled, or `null` if not assigned
  String traceFlags();

  /// The `traceparent` header as sent by the client, or `null` if absent
  String clientTraceparent();

  // the request: the request line, the values the edge determined, and the headers. Loggers read
  // the request only through these, they do not depend on how the edge transports its values.

  /// The method, [#NIL_METHOD] if no request was received, e.g. a timeout before it
  HttpMethod method();

  /// The request target as received, path and query
  String uri();

  /// The protocol version, [#NIL_VERSION] if no request was received, [#HTTP_3] over QUIC
  HttpVersion protocolVersion();

  /// The ingress the request is counted for: the configured wildcard pattern the host matched, or
  /// the host, see `ProxyMetrics.ingress`
  String ingress();

  /// ISO country code of the client address, `null` if unknown, see [IpTraitsHandler]
  String country();

  /// Autonomous system number of the client address as the lookup gave it, `null` if unknown
  String asn();

  /// Vendor of the known crawler of the request, `null` if none: the crawler of the client
  /// address, [IpTraits#crawler()], or the `User-Agent` entry that decided, see [DetectCrawler]
  String crawlerVendor();

  /// List name of the known crawler of the request, `null` if none
  String crawlerList();

  /// Tier of the known crawler of the request, as the header holds it, `null` if none
  String crawlerTier();

  /// Types of the known crawler of the request, separated by
  /// [IpTraitsHandler#TYPES_SEPARATOR], `null` if none
  String crawlerTypes();

  /// How the known crawler of the request was recognized, a `CrawlerMatch` label, `null` if none
  String crawlerMatch();

  /// The JA4 fingerprint of the TLS connection, `null` if not enabled or not taken
  String ja4();

  /// The request header fingerprint, version 1, `null` if not enabled, see [Sp1Fingerprint]
  String fingerprintSp1();

  /// The admission token the deflector accepted or issued, `null` if none
  String admissionToken();

  /// The original token of a verified admission history, `null` if none, see [Deflector]
  String admissionOriginalToken();

  /// Revisits of the verified admission history, `-1` without one
  long admissionRevisits();

  /// Value of [#challengeDelayMillis()] when the request measured none
  long NO_CHALLENGE_DELAY = Long.MIN_VALUE;

  /// Milliseconds from issuing the challenge to the request of a challenge resource,
  /// [#NO_CHALLENGE_DELAY] if not measured; negative if the challenge was issued by a node whose
  /// clock is ahead, see [Deflector#CHALLENGE_DELAY_HEADER]
  long challengeDelayMillis();

  /// Why the protection was bypassed, `null` if it was not, see [BypassCheck]
  String bypassReason();

  /// Traffic type the deflector determined, e.g. human or bot, `null` if none
  String trafficType();

  /// The request headers, for the header based fields: the user agent, the logged and the sampled
  /// headers. They include the headers the edge added, and the edge may have changed their order;
  /// read the edge's values through their accessors above, the names through
  /// [#clientHeaderNames()].
  HttpHeaders clientHeaders();

  /// Names of the request headers in the order and spelling the client sent them, before the edge
  /// changed any, see [FingerprintHandler]. Empty if no request was received.
  List<CharSequence> clientHeaderNames();

  /// The request headers as `Name: value` in the order and spelling the client sent them, without
  /// secrets, for a sampled request, see [FingerprintConfig#sampleHeadersInterval()]
  ///
  /// @return the headers, `null` if the request is not sampled
  List<String> sampleHeaders();

  /// Convenience method to retrieve the host from the host request header field. The host header
  /// will be sanitized early on. It is never null and only contains known values. If the request
  /// host is empty, the return value will be [SanitizeHostHandler#MISSING_HOST]. If it is not
  /// matching with any host that is serviced [SanitizeHostHandler#UNKNOWN_HOST] is returned. If the
  /// client request was not received [SanitizeHostHandler#NIL_HOST] is returned.
  ///
  /// Loggers take the host from here, not from the request headers.
  ///
  /// @see SanitizeHostHandler
  /// @return the requested host or a replacement token, never `null`.
  String requestHeaderHost();

  /// The final status sent to the client, code and reason phrase
  HttpResponseStatus responseStatus();

  /// The `Content-Type` of the response, `null` if none
  String responseContentType();

  /// Size, in bytes, of the message body sent. Total bytes sent, including header bytes and framing
  /// is [#bytesSent()]
  long contentBytes();

  /// Total bytes sent for this request including headers. However, this only accounts for HTTP
  /// traffic and does not include HTTPS
  long bytesSent();

  /// Total bytes received for this request including headers.
  long bytesReceived();

  /// Size, in bytes, of the request body received from the client
  long requestBodyBytes();

  long requestStartTimeMillis();

  /// Non-null if an error happened and the request did not complete successfully.
  Throwable error();

  /// Time from the connection establishment until request was received completely. For a second
  /// request in a keep alive connection this includes waiting time. If the request was never
  /// received completely or was erroneous, the end time is when the error response was generated.
  long receiveDurationNanos();

  /// Time between the ingress request was received completely and a significant response was
  /// received. Either the response was received completely, or it filled the output buffer, causing
  /// throttling until the client received it. This means the response time does not vary in case
  /// clients have a slow network. If the response from upstream was never received completely the
  /// end time is when the error response was generated.
  long responseTimeNanos();

  /// Total time from starting the request until the response was received completely by the client.
  /// This contains slow network on the client side, however, excludes connection handshake and
  /// transmission of the request headers.
  long totalDurationNanos();
}
