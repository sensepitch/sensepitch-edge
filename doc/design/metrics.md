# Metrics

The Prometheus metrics of the edge:
[`ProxyMetrics`](../../src/main/java/org/sensepitch/edge/ProxyMetrics.java) (ingress, protection,
upstream pool, QUIC),
[`ExposeRequestCountPerStatusCodeHandler`](
../../src/main/java/org/sensepitch/edge/ExposeRequestCountPerStatusCodeHandler.java)
(durations, sizes and traffic type, from the request log record),
[`RequestLogMetrics`](../../src/main/java/org/sensepitch/edge/RequestLogMetrics.java),
[`CircuitBreakerMetrics`](../../src/main/java/org/sensepitch/edge/CircuitBreakerMetrics.java),
[`TrackIngressConnectionsHandler`](
../../src/main/java/org/sensepitch/edge/TrackIngressConnectionsHandler.java),
[`NettyAllocatorMetrics`](../../src/main/java/org/sensepitch/edge/NettyAllocatorMetrics.java),
[`SslSetup`](../../src/main/java/org/sensepitch/edge/SslSetup.java) and the JVM metrics of the
Prometheus client, exported by
[`MetricsServer`](../../src/main/java/org/sensepitch/edge/MetricsServer.java). The operator
documentation is the README, "Exposed metrics". This document records the rules for metrics,
what they cost, and the inventory as the basis for stripping them. Written on 2026-12-01; the
rules marked as decided are the maintainer's, everything marked as proposal awaits a decision.

## Purpose and scope

Metrics are for alerts, dashboards and capacity: a few numbers per ingress and component that a
Prometheus scrapes every few seconds. Each request is also a record of the request log
([request-log.md](request-log.md)), with every detail; analysis of single requests or of rare
combinations belongs there, not into labels.

Two problems prompted this document:

- **Cost per request.** About 14 metric updates per request (see "Overview"), each a series lookup
  by `labelValues`, which builds a list of the label values and compares it with the keys of a
  `ConcurrentHashMap`. Profiled on 2026-12-01 (async-profiler 4.6, `itimer` and `alloc`, quiet
  development machine AMD Ryzen AI 7 PRO 360, benchmark step 10 KB, log off, 100 connections,
  see `performance-test/benchmark/README.md` "Profiling"): `labelValues` took 1.3 % of the CPU
  over HTTP/1.1 and 0.5 % over HTTP/3, the Prometheus client as a whole 4.7 % and 2.3 %
  (histogram buckets included); `labelValues` made 3.4 % and 5.7 % of the allocations.
- **Cardinality.** Some metrics multiply several labels, e.g. ingress × method × status code ×
  buckets; with many hosts that is tens of thousands of series, in the edge's memory, the scrape
  and Prometheus.

## Overview

Inventory of the edge's own metrics, 2026-12-01. Updated: per request (on the request path), per
connection, per upstream connection, per event (rare: errors, timeouts, rejections, reloads), or at
scrape (read from state when Prometheus scrapes). Series: the bound of the label combinations,
with `H` the number of ingress values (known hosts and wildcards plus 4 special hosts, see
`SanitizeHostHandler.SPECIAL_HOSTS`), `U` upstreams, `D` request log destinations; a histogram
has 17 series per label combination (14 buckets, `+Inf`, count, sum). README: documented in the
README's "Exposed metrics".

| Metric | Type | Labels | Series | Updated | README |
|---|---|---|---|---|---|
| `sensepitch_ingress_request_duration_seconds` | histogram | ingress, method, status_code | H × 9 × up to 502 × 17 | per request | no |
| `sensepitch_ingress_response_duration_seconds` | histogram | ingress, method, status_code | as above | per request | no |
| `sensepitch_ingress_request_size_bytes` | histogram | ingress | H × 17 | per request | no |
| `sensepitch_ingress_response_size_bytes` | histogram | ingress | H × 17 | per request | no |
| `sensepitch_ingress_request_flavor_count` | counter | flavor, country | 3 × about 250 | per request | yes |
| `sensepitch_ingress_requests_started` | counter | ingress | H | per request | no |
| `sensepitch_ingress_requests_completed` | counter | ingress | H | per request | no |
| `sensepitch_ingress_requests_aborted` | counter | ingress | H | per request | no |
| `sensepitch_ingress_requests_in_flight` | gauge | ingress | H | per request (twice) | no |
| `sensepitch_ingress_request_outcomes` | counter | ingress, outcome | H × 10 | per request | yes |
| `sensepitch_deflector_requests` | counter | ingress, outcome | H × 6 | per request (with protection) | yes |
| `sensepitch_challenge_delay_seconds` | histogram | ingress, file | H × 2 × 17 | per request of the challenge stylesheet or script | yes |
| `sensepitch_crawler_requests` | counter | ingress, vendor, tier, tag, admitted | H × list entries × 2 | per request from a known crawler | yes |
| `sensepitch_upstream_pool_connections_reused` | counter | upstream | U | per request | yes |
| `sensepitch_upstream_pool_connections_idle` | gauge | upstream | U | per request (twice) | yes |
| `sensepitch_upstream_pool_connections` | gauge | upstream | U | per upstream connection | yes |
| `sensepitch_upstream_pool_connections_opened`, `…_closed` | counter | upstream (, reason) | U, U × reasons | per upstream connection | yes |
| `sensepitch_upstream_pool_requests_rejected`, `…_retried` | counter | upstream | U | per event | yes |
| `sensepitch_upstream_errors` | counter | upstream, type | U × types | per event | yes |
| `sensepitch_ingress_request_errors` | counter | ingress, phase, type | H × 5 × 7 | per event | yes |
| `sensepitch_ingress_timeout` | counter | ingress, phase | H × 7 | per event | yes |
| `sensepitch_fallback_responses` | counter | ingress, upstream_status | H × statuses | per event | yes |
| `sensepitch_plain_http_requests` | counter | outcome | outcomes | per request of the plain HTTP listener | yes |
| `sensepitch_ingress_connections_opened`, `…_closed`, `…_active` | counter, gauge | – | 1 each | per connection | mentioned |
| `sensepitch_quic_handshakes`, `…_pending`, `sensepitch_quic_streams_rejected` | counter, gauge | outcome | 5, 1, 1 | per QUIC connection, per event | yes |
| `sensepitch_request_log_*` (dropped, export_failed, sent_records, sent_bytes, export_retries, post_duration_seconds, buffered_bytes, queued) | counter, histogram, gauge | destination | D, D × 17 | per batch | yes |
| `sensepitch_request_log_errors`, `sensepitch_ip_lookup_errors`, `sensepitch_known_crawlers_rejected` | counter | – | 1 each | per event | yes |
| `sensepitch_download_failures` | counter | source | 2 | per failed download, at most a few a day | yes |
| `sensepitch_download_last_check_timestamp_seconds`, `…_last_update_timestamp_seconds` | gauge | source | 2 each | per successful download attempt, about twice a day | yes |
| `sensepitch_circuitbreaker_*` | counter, gauge | component, name (, kind, from, to, reason, error) | per breaker × kinds | per call and event | yes |
| `sensepitch_tls_hosts_without_certificate`, `sensepitch_edge_server_live`, `sensepitch_netty_allocator_used_memory_bytes` | gauge | (ingress) | 1, H, few | at scrape | yes |
| JVM metrics of the Prometheus client | various | various | about 100 | at scrape | yes (memory) |

Updates per request on the normal path (HTTP/1.1 or HTTP/3, protection on, upstream from the
pool): started and in flight (2), completed or aborted and in flight (2), outcome (1), deflector
(1), crawler (0 or 1), four histogram observations and the traffic type (5), upstream pool reused,
idle out and back (3): about 14.

Nothing in the repository depends on a single metric: the chart ships a `ServiceMonitor`, no
alert rules or dashboards; the benchmark reads none of the edge's metrics (checked 2026-12-01).

## Design decisions

### Every label value is bounded, never taken from the request

Decided earlier, see `AGENTS.md`. A value a client controls (host header, path, address, method)
is never a label value as such: the ingress is the matching known host or wildcard, or one of
the special hosts (`ProxyMetrics` class doc); the method is replaced by `INVALID` in
`SanitizeHostHandler` when it is not one of seven supported methods, and mapped to `_OTHER` again
when it becomes a label (`RequestLogFieldsWriter.knownMethod`, a second bound since 2026-12-01);
status codes are capped to 99–600; the traffic type, the country, the crawler list entries come
from the edge, its IP databases and its configuration. The two method sets
(`SUPPORTED_HTTP_METHODS`, seven methods, and `KNOWN_METHODS`, nine) exist side by side; see the
proposals.

### No `labelValues` on the request path, only for rare events

Decided by the maintainer on 2026-12-01, replacing the rule "call `labelValues` per event" of
`AGENTS.md`. On the request path the data points are resolved in advance; a lookup by label
values remains for rare events (errors, timeouts, rejections, reloads). How to resolve in advance
(proposal):

- per upstream: `DefaultUpstream` and its pool resolve their data points when they are created; a
  reload creates new upstream instances anyway;
- per ingress: the data points of an ingress are resolved when a state is built and replaced with
  it on a reload; a request finds them with one lookup by its ingress, which it does today anyway
  for the label value;
- a status code label (if kept) by an array per ingress, filled on first use.

### Every request level event is counted

Decided earlier, see `AGENTS.md` and the `ProxyLogger` class doc: a request level event is
counted, or represented in the request log. Stripping metrics must keep this for the events,
i.e. the error, timeout and rejection counters stay.

## Proposals

For the maintainer's decision; each removal is an incompatible change for dashboards and alerts
and goes into the README with its date.

1. **Drop `sensepitch_ingress_requests_started`, `…_completed`, `…_aborted`.** `…_request_outcomes`
   counts every finished request by outcome; started minus finished is in flight. Keep the in
   flight count for the shutdown report (`Proxy`), as a scrape-time gauge read from a counter per
   ingress, or without the ingress label.
2. **One latency histogram instead of two, with fewer labels.** Keep
   `sensepitch_ingress_response_duration_seconds` (from the complete request to the first byte of
   the response, the upstream's share, not the client's), by ingress and status class (`2xx` …
   `5xx`), without method; drop `…_request_duration_seconds`, whose total is dominated by the
   client's connection and is in the request log. Worst case from H × 9 × 502 × 17 to H × 5 × 17
   series.
3. **Sizes as counters, or not at all.** The two size histograms become
   `sensepitch_ingress_received_bytes_total` and `…_sent_bytes_total` by ingress (traffic volume),
   or are dropped; the distribution is in the request log.
4. **Drop `sensepitch_ingress_request_flavor_count` (traffic type × country).** An analysis of the
   traffic, up to about 750 series, better answered by the request log; the share of bot traffic
   per ingress remains in `sensepitch_deflector_requests`.
5. **Upstream pool gauges at scrape.** `…_connections_idle` and `…_connections` read the pool's
   sizes when scraped instead of two updates per request.
6. **One method set.** `SanitizeHostHandler.SUPPORTED_HTTP_METHODS` and
   `RequestLogFieldsWriter.KNOWN_METHODS` merged, or one derived from the other, so the request log
   and the metrics agree on what an unknown method is.
7. **Review `sensepitch_crawler_requests`.** Five labels; the tag and tier per list entry make it
   grow with the lists. Decide which question it answers (which crawlers come, are they admitted)
   and drop the labels that do not serve it.

With 1 to 5, the updates per request drop from about 14 to about 7, each without a series lookup,
and the per request metrics shrink to the outcome, the protection, one latency histogram and the
upstream reuse.

## Alternatives considered

- **Keep all metrics, resolve the data points in advance only.** Saves the lookups (about 1 % of
  CPU, 3–6 % of allocations, see "Purpose and scope"), not the updates and histogram observations,
  nor the series. Part of the plan anyway, not sufficient alone.
- **Derive all request metrics from the request log.** The log is already written per request; a
  log pipeline could aggregate it. Moves the cost elsewhere and makes alerts depend on the log
  pipeline; not now.

## Limitations

- The series bounds are worst cases from the code, not measured on a production scrape.
- The profile numbers are from one machine and one benchmark step each; they show the order of
  magnitude.

## Planned improvements

The decisions on the proposals, then the implementation, in `NOT-YET.md`, "Metrics: strip and
resolve in advance".
