
# Sensepitch Edge

[![CI](https://github.com/sensepitch/sensepitch/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/sensepitch/sensepitch/actions/workflows/ci.yml)
[![Nightly](https://github.com/sensepitch/sensepitch/actions/workflows/nightly.yml/badge.svg)](https://github.com/sensepitch/sensepitch/actions/workflows/nightly.yml)
[![Line coverage](https://raw.githubusercontent.com/sensepitch/sensepitch/badges/badges/jacoco.svg)](https://github.com/sensepitch/sensepitch/actions/workflows/ci.yml?query=branch%3Amain)
[![Branch coverage](https://raw.githubusercontent.com/sensepitch/sensepitch/badges/badges/branches.svg)](https://github.com/sensepitch/sensepitch/actions/workflows/ci.yml?query=branch%3Amain)

Sensepitch Edge is a reverse proxy that improves the availability of web apps by absorbing malicious or excessive traffic, ensuring continuous, low‑latency service.

The terms used in this README and the code are defined in the [glossary](doc/glossary.md).

## Goals

- Ingress / reverse proxy for public facing web applications
- Replacement for other ingress controllers or reverse proxies like NGINX, Openresty, Caddy, Traefik
- Protection from malicious robots, DoS attacks or scanners
- Detect and don't block legitimate crawlers
- Make CAPTCHAs or other protection mechanisms within the applications redundant
- Improve site delivery performance, e.g. by SSL offloading, optimized HTTP protocol handling, caching, compression
- "Waiting room": Ensure healthy applications and consistent UX for users in high load situations and provide a sensible message to users that cannot be served at the moment 
- high concurrent and low latency operation, performance level similar to proven high RPS server like NGINX
- Sensible defaults for good OOTB experience
- Secure by design: only encrypted client traffic is routed, plain HTTP is redirected to HTTPS,
  see [encrypted transport](doc/design/encrypted-transport.md)

## Non Goals

- API gateway capabilities, like access control, rate limiting and accounting.
- Security enforcement

## Architecture

Sensepitch Edge is based on Netty, the Java VM and Boring SSL.

Netty provides a solid HTTP core implementation for more than a decade. On the other hand, Java was not a good choice for building edge servers. The problem is high startup times and unpredictable, stop the world, garbage collection pauses of one second or more. The GC pauses lead to response time spikes but also intermittent failures because of resource overflows when unprocessed requests are queued.

In 2025 the JDK’s ZGC virtually eliminates stop‑the‑world pauses (<2ms typical). The startup of Sensepitch Edge is already fast
because of its minimal dependencies. Additional techniques are available to reduce startup time, like GraalVM, s can be reduced more. Another approach to reduce startup times 
is the OpenJDK project (called project Leyden).

Traditionally, the JVM was avoided at the network edge because of long start‑up times and unpredictable “stop‑the‑world” garbage‑collection (GC) pauses. In 2025, however, the JDK's ZGC eliminates stop-the-world pauses. Because of the small footprint Sensepitch Edge already starts quickly. Adding additional technologies like class‑data sharing, GraalVM native images or the forthcoming OpenJDK **Project Leyden** can cut start‑up further.

## Performance

The edge is compared with NGINX and HAProxy as TLS reverse proxies in front of the same upstream,
an NGINX serving static files, on one machine. The benchmark, its method and how to run it are in
[performance-test/benchmark](performance-test/benchmark/README.md); the summary of the run below
with all results and the machine data is in
[performance-test/runs/2026-11-28-175511-benchmark-diligent](performance-test/runs/2026-11-28-175511-benchmark-diligent/summary.md).

- Run 2026-11-28, mode `diligent`: each variant three times, 10 s warm-up, 10 s measured, a fresh
  proxy per step, the median of the three; 162 steps, no request failed.
- Machine: notebook, AMD Ryzen AI 7 PRO 360 (16 threads), Linux 7.0, load generator, proxies and
  upstream on the same machine.
- Edge `afabfad` on OpenJDK 25.0.5 with `-XX:+UseZGC`, protection on with the files bypassed;
  NGINX 1.29.0; HAProxy 3.2.27; load generator `shb` (io_uring, HTTP/1.1, closed loop).
- Every proxy with its request or access log written to standard out, and without.

10 KB responses, requests per second (median), p99 latency (median, ms), and the proxy's CPU
cores per 10 000 requests per second:

| Connections | Log | NGINX | HAProxy | Edge | Edge / NGINX |
|---|---|---|---|---|---|
| 10 | on | 53,772 · 0.44 ms · 0.72 | 56,330 · 0.39 ms · 0.83 | 40,073 · 0.80 ms · 1.52 | 75 % |
| 10 | off | 59,760 · 0.39 ms · 0.65 | 63,360 · 0.34 ms · 0.74 | 52,006 · 0.56 ms · 1.03 | 87 % |
| 100 | on | 81,557 · 4.43 ms · 0.80 | 79,875 · 4.22 ms · 0.91 | 53,416 · 6.70 ms · 1.45 | 65 % |
| 100 | off | 90,176 · 3.96 ms · 0.76 | 81,669 · 4.02 ms · 0.83 | 65,077 · 4.99 ms · 1.15 | 72 % |
| 1 000 | on | 83,335 · 43.06 ms · 0.91 | 64,113 · 30.45 ms · 1.28 | 53,225 · 67.24 ms · 1.52 | 64 % |
| 1 000 | off | 89,613 · 41.67 ms · 0.83 | 72,573 · 29.45 ms · 1.13 | 64,252 · 48.29 ms · 1.21 | 72 % |

In short:

- The edge reaches 56–87 % of the throughput of NGINX and 61–90 % of HAProxy over all sizes
  (0 B, 512 B, 10 KB) and connection counts; closest with 10 connections, furthest with 100
  connections and the log on.
- It needs about 1.4 to 2.5 times the CPU of NGINX per request. With 10 connections the machine is
  not saturated, and the latency per request decides; with 100 and 1 000 the CPU does, see
  [What the steps measure](performance-test/benchmark/README.md#what-the-steps-measure).
- The request log costs the edge 13 to 23 % of its throughput, NGINX 5 to 12 %: the log is the
  most promising place for optimisation.
- With 1 000 connections the tail latency of the edge is the highest, with 10 KB p99 48–67 ms
  against 42–43 ms for NGINX and 29–30 ms for HAProxy.

The load generator shares the machine, so with 100 and 1 000 connections the proxies compete with
it for the CPU; the cores per 10 000 requests per second are the fairer comparison there. The
loop is closed, each connection waits for its answer, so the latencies leave out the requests a
stalled proxy would have delayed. Earlier numbers in this section, measured in 2025 with vegeta,
are replaced: vegeta itself was the bottleneck on one machine, the proxies were measured without
warm-up, and NGINX wrote its access log while the edge did not, see
[performance-test/runs/2026-11-27-upstream-pool](performance-test/runs/2026-11-27-upstream-pool/README.md).

The edge is started with ZGC for short pauses:

    java -XX:+UseZGC --enable-native-access=ALL-UNNAMED -jar target/sensepitch-edge-*-with-dependencies.jar

On Java 25, `--enable-native-access=ALL-UNNAMED` lets Netty 4.2.17 use the foreign linker to call
libc's `malloc` and `free` directly. These allocations bypass both JVM direct buffer accounting and
native memory tracking. Use Netty's allocator metrics and process RSS to monitor them, see
[Exposed metrics](#exposed-metrics). The shaded JAR sets `Enable-Native-Access: ALL-UNNAMED` in its
manifest, so `java -jar` enables native access also without the flag.

## Proof of concept - phase 1

- Analyze and validate performance Netty based proxy approach
- Validate simple bypass / legitimate crawler detection capabilities
- Validate that PoW challenge is answered by user browsers
- Production experience, monitoring, possible protocol errors, etc.
- Collect legitimate clients that are not real browsers

## Roadmap / TODOs

See [TODO.md](TODO.md) for the current focus and [NOT-YET.md](NOT-YET.md) for optional work
parked for later.

## Resources

### Netty

- [Netty, the IO framework that propels them all By Stephane LANDELLE](https://www.youtube.com/watch?v=NvnOg6g4114)

### HTTP 1.1 Connection Management with Keep Alive

Robust keep alive is a bit different from what the HTTP/1.1 standard defines.

A connection stays open after a response when the client asked for keep-alive and the response
length is known; the response then carries `Keep-Alive: timeout=<receiveTimeoutSeconds>`. If the
response starts before the client has sent the complete request body, e.g. an early `413` of the
upstream, it carries `Connection: close`, and the connection is closed in stages, see below. The
rules are in the doc of `IngressTimeoutHandler`.

A connection that ends while the client may still be sending its request, after an early
response, a `408`, a `413`, a `400` for a method that cannot carry a body, the `400`, `414` or
`431` of a request the edge cannot decode, or the redirect of a `POST` on the plain HTTP
listener, is closed in stages (RFC 9112, section 9.6): with
TLS a `close_notify` is sent, the edge shuts down its side of the connection, drops what the
client still sends, and closes when the client closes, or at the first of three bounds in
`listen.connection`:

- `lingerIdleSeconds` (default 2): nothing received for this long.
- `lingerTotalSeconds` (default 10): this long after the answer.
- `lingerMaxBytes` (default 2097152, 2 MiB): more than this dropped.

`0` in any of the three switches the staged close off: such a connection is closed at once, and a
client still sending gets a reset. Ending by one of these bounds is counted with the phase
`linger`. A connection that ends after a complete request is closed at once. The shutdown closes a
lingering connection at once, see [Shutdown](#shutdown). See `LingeringClose` and
[lingering-close-draft.md](doc/design/lingering-close-draft.md).

Changed on 2026-11-30: before, such a connection was closed at once, and a client still sending
its body got a reset, which made its write fail and could erase the answer before it was read.
The rest of a body after an early response is no longer read until its end under
`receiveTimeoutSeconds`, counted as `receive_after_send`; it is dropped under the bounds above,
counted as `linger`. Replace `receive_after_send` with `linger` in dashboards and alerts.

New on 2026-11-30: the bounds of the staged close are the keys `lingerIdleSeconds`,
`lingerTotalSeconds` and `lingerMaxBytes`; a configuration without them gets the defaults above,
nothing to change. Like all of `listen.connection` they need a restart.

The timeouts are set in `listen.connection` (`ConnectionConfig`). They name the direction on the
client connection: the edge *receives* the HTTP request, the message the client sends, and
*sends* the response.

- `receiveTimeoutSeconds` (default 30): the head of the HTTP request has no timeout of its own,
  the wait for it and receiving it are one total of this time, from the connection or from the
  end of the previous response. For the body it is an idle timeout: every part of the body moves
  it, so it does not bound a slow upload. The plain HTTP listener (`listen.httpPort`) bounds the
  head the same way, from the connection, and answers `408`.
- `minReceiveBodyBytesPerSecond` (default 500) and `receiveBodyGraceSeconds` (default 20): a
  minimum average rate for the body. The body must be complete by its head plus the grace time
  plus the received bytes divided by the rate, like Apache's `MinRate`; a client that falls behind,
  and has no response yet, gets a `408` and the connection is closed. `0` switches the rate off.
  Only the time in which the edge reads counts: while the edge itself stops reading, waiting for
  the upstream connection or for an upstream that takes the body slowly, the deadline moves later.
  `receiveTimeoutSeconds` and `receiveBodyTimeoutSeconds` still run during such a pause.
- `receiveBodyTimeoutSeconds` (default 300): the total time to receive the body, counted from the
  complete head; a client that has not sent the whole body by then, and has no response yet, gets
  a `408` and the connection is closed, whatever its speed: at 1 MB/s about 300 MB fit. `0`
  switches it off.
- `httpResponseTimeoutSeconds` (default 15): the time from the end of the HTTP request until the
  response starts; then the client gets a `504`.
- `sendTimeoutSeconds` (default 30): an idle timeout for sending the response, the only bound
  for sending it: there is no total and no minimum rate, so a client that reads slowly keeps the
  connection, and the upstream connection, as long as it takes bytes. Every byte the client takes
  counts, also a part of a large chunk; the edge looks when the timeout is due, so a client that
  stops reading is closed between one and two times the timeout after its last byte. It applies to
  a `408` of the edge too: before 2026-11-29 a client that did not read its `408` kept the
  connection open without a timer. Before 2026-11-30 only a completed write counted, so a slow but
  steady reader of one large chunk could be closed while it was still reading.

None of them bounds the whole request. Every timeout is counted in
[`sensepitch_ingress_timeout_total`](#sensepitch_ingress_timeout_totalingressphase).

Renamed on 2026-11-29, change existing configurations and environment variables:
`readTimeoutSeconds` is `receiveTimeoutSeconds`, `writeTimeoutSeconds` is `sendTimeoutSeconds`,
`requestTimeoutSeconds` is `receiveBodyTimeoutSeconds` and `responseTimeoutSeconds` is
`httpResponseTimeoutSeconds`.

Since 2026-11-29 the plain HTTP listener closes a connection that does not send a complete head
within `receiveTimeoutSeconds`, with a `408`; before, such a connection stayed open until the edge
stopped.

Changed on 2026-11-30: `receiveBodyTimeoutSeconds` is 300 s by default, before it was off. An
upload that takes longer gets a `408`, counted as `receive_body_total`; raise the key, or set it
to `0`, for larger uploads over slow links.

New on 2026-11-29, on by default: a body that arrives slower than 500 bytes/s on average after the
first 20 s gets a `408`, counted as `receive_body_rate`. Uploads over slow links may need a lower
`minReceiveBodyBytesPerSecond` or a longer `receiveBodyGraceSeconds`; `0` switches the rate off.

`maxInitialLineLength` (default 4096 bytes) and `maxHeaderSize` (default 8192 bytes, all header
lines together) limit the request head on both listeners. On the TLS listener a longer request line
gets `414` and a larger header `431`, outcome `request_too_large`; the plain HTTP listener answers
both with `400`. Large cookies or tokens may need a higher `maxHeaderSize`; other proxies refuse at
9000 (NGINX) to 70000 bytes (Envoy), see
[request-body-limit-draft.md](doc/design/request-body-limit-draft.md). Lowering the limits gives
no real protection against attacks such as Slowloris, which sends the head slowly. On the TLS
listener a client can make the edge buffer one incomplete TLS record of up to 16 KiB before the
head is even decoded, more than the two defaults together. See
[slow-client-protection-draft.md](doc/design/slow-client-protection-draft.md).

A request body the edge cannot decode, e.g. a malformed chunk size, a chunk not followed by CRLF
or an invalid trailer, ends the request: the upstream never gets the end of the body, so it cannot
take the truncated body as complete. The client gets `400` with `Connection: close`, or, when the
response has already started, the connection is closed. Before 2026-11-29 the upstream got the end
of the body.

`maxRequestBodyBytes` limits the body of a request on the TLS listener; `0`, the default, is no
limit. A `Content-Length` above it gets `413` with `Connection: close` before a site or upstream
sees the request. A chunked body that grows above it ends the request: `413` with
`Connection: close` while no response has started, otherwise the connection is closed; the
upstream never gets the end of the body. Both have the outcome `request_too_large`. Nothing read
on the connection after the refusal is passed on, not even a pipelined request.

A `GET`, `HEAD` or `DELETE` request whose head announces a body, `Transfer-Encoding: chunked` or
a `Content-Length` above `0`, gets `400` with `Connection: close` before a site or upstream sees
the request; `Content-Length: 0` passes. RFC 9110 gives such a body no defined meaning and names
its potential for request smuggling. It is logged with the outcome `completed` and the source
`edge`, the connection is closed after the `400`, and nothing read after it is passed on. New on
2026-11-30, before such a body was forwarded: a client that sends one now fails.

- https://developer.mozilla.org/en-US/docs/Web/HTTP/Reference/Status/408
- https://developer.mozilla.org/en-US/docs/Web/HTTP/Reference/Headers/Keep-Alive
- https://developer.mozilla.org/en-US/docs/Web/HTTP/Guides/Connection_management_in_HTTP_1.x

## Exposed metrics

Metrics are exposed via prometheus at `http://<host>:9400/metrics`, the port is set with
`metrics.prometheus.port`, `metrics.disabled: true` switches the export off. This section picks out
metrics that should be monitored.

### `process_resident_memory_bytes`

Total memory consumption of the process as reported by the OS. This is the metric to watch for memory
growth: it covers every allocation whichever way it was made, and it is what the container limit and
the OOM killer act on.

Do not use `process_virtual_memory_bytes` for that. With ZGC the JVM reserves about 252 GiB of
address space at startup, measured against 306 MB resident, so a 100 MiB leak would be a 0.04 percent
change. It is also not monotonic with usage: measured with G1, a 100 MiB allocation moved virtual
memory by 445 MB, and freeing it again moved virtual memory *up* by a further 31 MB while resident
memory fell by 105 MB. It is useful only as a secondary signal, for memory that is reserved and never
touched.

### `jvm_memory_used_bytes{area="heap"}` and `jvm_memory_used_bytes{area="nonheap"}` 

Java heap, which is used for allocating objects and nonheap which is used for JVM internals.
The `nonheap` does not include direct buffers.

### `jvm_buffer_pool_used_bytes{pool="direct"}`

Direct byte buffers as accounted by `java.nio`, including `ByteBuffer.allocateDirect`. With Java 25,
Netty 4.2.17 and native access enabled, Netty's unpooled, pooled and adaptive allocators use libc
directly and do not appear here. Without native access, unpooled buffers fall back to
`ByteBuffer.allocateDirect` and appear here, while pooling allocators can use an Arena that remains
outside this accounting. Use Netty's own metrics for consistent allocator coverage.

### `sensepitch_netty_allocator_used_memory_bytes`

Memory usage of Netty allocators, labelled by `allocator` (`pooled`, `unpooled`, `default`) and `type`
(`direct`, `heap`). Always available. Reports how much memory is in use by the application, not how much
is reserved by the allocator.

`default` is the allocator both the ingress and the upstream connections use, so it is the one to
watch. `pooled` should stay at zero. `unpooled` is the static content cached at startup, a constant.
Only `Unpooled.buffer()` and `Unpooled.directBuffer()` are counted; `copiedBuffer` and
`wrappedBuffer` bypass the allocator and land in the heap metrics instead.

### `jvm_native_memory_committed_bytes{pool="Other"}`

HotSpot's accounting of miscellaneous native allocations, including `java.lang.foreign.Arena`
memory. This does **not** cover Netty's direct libc allocations when native access is enabled.
Needs `-XX:NativeMemoryTracking=summary` at startup, which costs 5 to 10 percent JVM performance
and is a HotSpot feature, so it is off by default and the series are absent without it.

### Tracking down memory growth

1. `process_resident_memory_bytes` rising steadily is the alert.
2. `jvm_memory_used_bytes{area="heap"}` separates a heap problem from an off heap one.
3. `sensepitch_netty_allocator_used_memory_bytes` says which allocator holds it.
4. `jvm_native_memory_committed_bytes{pool="Other"}` helps investigate native allocations tracked
   by HotSpot, but excludes Netty's direct libc allocations with native access enabled.
5. Netty's JFR events give per allocation detail. `io.netty.AllocateChunk`, `io.netty.FreeChunk`,
   `io.netty.AllocateBuffer` and `io.netty.FreeBuffer` carry the allocator type, the size, whether
   the memory is direct, and the address, so allocations and frees can be paired up. Record with
   `jcmd <pid> JFR.start settings=<profile>` using Netty's `Netty Allocator Events.jfc`; the events
   are off by default because they are expensive. See
   [Analyzing Memory Allocator Behavior](https://github.com/netty/netty/wiki/Analyzing-Memory-Allocator-Behavior),
   which also describes `AllocationPatternSimulator` for comparing the pooled and the adaptive
   allocator on a recorded profile.

Leaked buffers are reported separately. Netty's leak detector runs at level `SIMPLE` by default and
logs a buffer that is garbage collected without having been released; raise it with
`-Dio.netty.leakDetection.level=advanced` or `paranoid`. Detection is sampled, so a report means a
real leak while silence proves nothing.

### `sensepitch_deflector_requests_total{ingress="...",outcome="..."}`

Requests handled by the deflector protection, by `ingress` (the requested host, like in the other
`sensepitch_ingress_*` metrics) and `outcome`:

- `passed`: valid admission cookie, the request goes to the upstream
- `bypassed`: no admission cookie, but a configured bypass or a detected crawler lets it through
- `method_rejected`: method other than GET without admission or bypass; empty 403 response
- `challenge_sent`: the challenge page was sent
- `answer_accepted`: correct challenge answer, the admission cookie was issued
- `answer_rejected`: wrong or incomplete answer

A high ratio of `challenge_sent` to `answer_accepted` is normal under bot traffic. Many
`answer_rejected` hint at clients trying to forge answers. Requests for the challenge's scripts and
styles are not counted.

### `sensepitch_challenge_delay_seconds{ingress="...",file="..."}`

Histogram of the time from sending the challenge page to the request of its stylesheet
(`file="style.css"`, about one round trip of a new client) or its script (`file="script.js"`,
plus the time the browser takes to parse the page). Measured from the issue time of the challenge
in the browser's `sensepitch-ch` cookie, so it needs the clocks of the nodes in sync; a negative
delay is not observed, the request log shows it in `sensepitch.protection.challenge_delay_ms`.

### `sensepitch_crawler_requests_total{ingress="...",vendor="...",tier="...",tag="...",admitted="...",match="..."}`

Requests of a known crawler (see [Crawler IP lists](#crawler-ip-lists)) that reach the
deflector, by `ingress` and the crawler the request carries: the most relevant list of the
address, or the `User-Agent` entry that let the request through instead, or the matched entry if
the address matches no list. Its `vendor` (the crawler operator of an entry), `tier` and each of its
types as `tag`, so a request counts once per type; a crawler without types counts once with
`tag="none"`. `match` is how it was recognized: `ip`, `ua-exact`, `ua-prefix`, `ua-fragment` or
`ua-regexp`. `admitted` is `true` when that crawler let the request bypass the protection and
`false` otherwise: a tier above `admittedTierLevel`, an excluded type, a request without
`User-Agent`, or a request let through by an admission cookie or a configured bypass. The labels
come from the loaded lists and entries, so they bound the number of series. Requests to a site
without protection are not counted. Before 2026-12-07 only the list of the address was counted,
without `match`.

### `sensepitch_ingress_request_outcomes_total{ingress="...",outcome="..."}`

Every request, counted when it is logged, by `ingress` (the requested host) and `outcome`, the
value of `sensepitch.request.outcome` in the request log, see [Request outcome](#request-outcome).
The counts match the request log: one per record. An outcome appears once it happened for the
ingress.

The share of failed requests is the rate of all outcomes except `completed`, divided by the rate
of all outcomes. `upstream_*` points to the upstream, `request_timeout`, `request_too_large`,
`response_write_timeout` and `client_aborted` to the client.

### `sensepitch_ingress_timeout_total{ingress="...",phase="..."}`

Timeouts of the client connection, by `ingress` and `phase`, see
[HTTP 1.1 Connection Management](#http-11-connection-management-with-keep-alive):

| Phase | The client did not … in time |
| --- | --- |
| `receive_handshake` | complete the TLS handshake; the connection is closed without a response |
| `receive_head` | send the head of the HTTP request, answered with `408`; also counts idle keep-alive connections and preconnects, as `ingress` `nil_host`, and the plain HTTP listener, as `ingress` `plain_http` |
| `receive_body_idle` | send the next part of the body (`receiveTimeoutSeconds`) |
| `receive_body_total` | send the whole body (`receiveBodyTimeoutSeconds`) |
| `receive_body_rate` | send the body at the minimum rate (`minReceiveBodyBytesPerSecond` after `receiveBodyGraceSeconds`) |
| `linger` | stop sending after the answer to its incomplete request: nothing for `lingerIdleSeconds`, `lingerTotalSeconds` in total or more than `lingerMaxBytes` (default 2 s, 10 s, 2 MiB), the connection is closed, see [connection management](#http-11-connection-management-with-keep-alive); since 2026-11-30, replaces `receive_after_send` |
| `send_body_idle` | take a byte of the response (`sendTimeoutSeconds`) |

Renamed on 2026-11-29 from `sensepitch_ingress_receive_timeout_total`, whose phases were
`first_request` and `keep_alive` (now `receive_head`, or `receive_body_idle` for a stalled body),
`request_total` (now `receive_body_total`) and `after_response` (now `receive_after_send`).
`send_body_idle` is new; such a request has the outcome `response_write_timeout`.

Changed on 2026-11-30: a receive timeout of the plain HTTP listener is counted with
`ingress="plain_http"`, before with `ingress="nil_host"`; dashboards and alerts that select it
there must change.

### `sensepitch_fallback_responses_total{ingress="...",upstream_status="..."}`

Upstream `500` and `503` responses replaced by a fallback page, by `ingress` and the replaced
status. A replaced response counts as `completed` in the outcome metric, so this is where a failing
upstream behind a fallback shows, see [Fallback / maintenance pages](#fallback--maintenance-pages).

### `sensepitch_ingress_request_flavor_count_total{flavor="...",country="..."}`

Requests by traffic type and client country. `flavor` is the value of the `Sp-Traffic-Type`
header: `human`, `bot` or `unknown`, also when no protection handled the request. Before the
`Sp-*` headers, the values were `user`, `crawler`, `deflect` and `unknown`.

### `sensepitch_plain_http_requests_total{outcome="..."}`

Requests on the plain HTTP listener, which only redirects to HTTPS and is not in the request
log, see [encrypted transport](doc/design/encrypted-transport.md). `outcome` is `redirect` for a
served host, `unknown_host` for a host the edge does not serve, and `bad_request` for a missing,
repeated or malformed host or an undecodable request; both are answered with `400`.

### `sensepitch_known_crawlers_rejected_total`

Failed reads of the known crawler zips (`ipLookup.knownCrawlers`, see
[Crawler IP lists](#crawler-ip-lists)): a missing directory, one without zip files, a broken zip
or one of an unknown format version. The reload is rejected and the active lists stay; the error
is in the log. Worth an alert: the lists go stale until the directory is fixed.

### `sensepitch_download_failures_total{source="..."}`

Failed downloads into the `process.scratchDirectory`, see
[Downloads into the scratch directory](#downloads-into-the-scratch-directory), by `source`:
`known_crawlers` or `ipinfo`. Each failure is logged with the source and the HTTP status, the
reason the file was rejected or the exception class. The active copy stays, the download is
retried. Worth an alert when it keeps growing: the data goes stale.

### `sensepitch_download_last_check_timestamp_seconds{source="..."}` and `sensepitch_download_last_update_timestamp_seconds{source="..."}`

The time, in seconds since the epoch, of the last successful download attempt by `source`, and
of the last one that brought a new copy. A check that finds the copy current (crawler zips not
modified, IPinfo checksum unchanged) sets only the first. A series appears with the first
success. Worth an alert when `time() - sensepitch_download_last_check_timestamp_seconds` exceeds
a day: the refresh runs every 11 to 12 hours, so the data is no longer refreshed. The log shows
a new copy at `INFO` (`New copy downloaded: <source>`), a current one at `DEBUG`, and when the
first refresh of a source is scheduled.

### `sensepitch_tls_hosts_without_certificate`

Known hosts of `listen.letsEncrypt` whose key or certificate file is missing, in the active
configuration; their handshakes get the default certificate, see
[Configuration reload](#configuration-reload). The log names the hosts and files. Worth an alert
when it stays above 0: the certificate of a new host was not issued, or a Secret is not mounted.

### `sensepitch_quic_handshakes_total{outcome="..."}` and `sensepitch_quic_handshakes_pending`

The handshakes of the [HTTP/3 listener](#http3-over-quic) by outcome: `completed`, `failed`,
`timeout` (not complete after `listen.quic.handshakeTimeoutSeconds`), `rejected_limit` (more than
`listen.quic.maxPendingHandshakes` were pending) and `rejected_shutdown`. The gauge counts the
handshakes not complete yet. A failed handshake has no request, so the counter is all that
records it. Worth an alert: a growing `rejected_limit`, a flood of handshakes. Without QUIC the
gauge is 0 and the counter has no series. The established QUIC connections are counted in
`sensepitch_ingress_connections_*` with the TCP ones.

`sensepitch_quic_streams_rejected_total` counts the HTTP/3 requests a connection rejected after
its GOAWAY on shutdown, before the request was read, so they have no request log record; the
client retries them on a new connection.

### Request level errors

A failure that can happen per request or connection is never logged as an error, an outage or an
attack would flood the log. It is counted. When the request log shows it with a failure status,
`499` or `5xx`, e.g. a client abort, a timeout or a failing upstream with outcome and cause, there
is no line in the diagnostic log;
otherwise it is logged at debug level with the details, the first occurrence of each kind at
warning:

- `sensepitch_ingress_request_errors_total{ingress,phase,type}`: exceptions on the client
  connection. `type="other"` is an unexpected exception, possibly a bug, worth an alert; `ja4` a
  failed TLS fingerprint; `reset` a connection the client reset, over HTTP/3 also a request
  stream, e.g. a request the browser cancelled; `http3` an HTTP/3 or QUIC protocol error of the
  client, e.g. a header section above `maxInitialLineLength` plus `maxHeaderSize`, which ends the
  QUIC connection.
- `sensepitch_upstream_errors_total{upstream,type}`: an upstream that closed the connection
  before its response was complete (`closed_in_flight`, the request outcome is `upstream_closed`),
  sent data after the response (`unexpected_data`) or failed after it
  (`exception_without_request`). A close by the edge, e.g. after a timeout or when the client
  left, is not counted. Before, it was, so a client leaving during a response counted as
  `closed_in_flight`.
- `sensepitch_request_log_errors_total`: request log records that could not be written.
- `sensepitch_ip_lookup_errors_total`: failed lookups in an IP database, e.g. a corrupt file.

To see the details, enable debug for the package `org.sensepitch.edge` in the Log4j2
configuration.

### Upstream connection pool: `sensepitch_upstream_pool_*{upstream="..."}`

The connections to the upstreams, see [Upstream connections](#upstream-connections), labelled by
the upstream name. With `connectionPool.disabled: true` the connections are still counted and
limited, nothing is reused, idle or retried:

- `sensepitch_upstream_pool_connections_opened_total`: connections opened. Compared with
  `sensepitch_upstream_pool_connections_reused_total`, the requests sent on a kept-alive
  connection, it shows how well the connections are reused.
- `sensepitch_upstream_pool_connections`: open connections, in use, idle and connecting, of all
  event loops; what `maxConnections` limits.
- `sensepitch_upstream_pool_connections_idle`: idle connections, of all event loops.
- `sensepitch_upstream_pool_connections_closed_total{reason}`: connections closed, each opened
  connection once, so opened minus closed is the number of connected ones. `reason`:
  - `closed_by_upstream`: the upstream closed or reset the connection, in use or idle. Many of
    them mean the upstream's keep-alive timeout is shorter than `idleTimeoutMillis`.
  - `idle_timeout`: idle for `idleTimeoutMillis`.
  - `not_reusable`: the edge closed it after its request, because the exchange did not end
    cleanly (e.g. a timeout, the client left, a response without keep-alive) or the pool is
    disabled.
  - `unexpected_data`: the edge closed it, because the upstream sent data without a request.
  - `exception`: the edge closed it after an error on the connection that is no I/O error.
  - `removed`: a reload removed or changed the upstream.
  - `shutdown`: closed at shutdown.
- `sensepitch_upstream_pool_requests_rejected_total`: requests rejected with `503`, because the
  upstream had `maxConnections` connections open; the request outcome is
  `upstream_connection_limit`. It should stay at zero; if not, raise `maxConnections` or look at
  why the upstream is slow.
- `sensepitch_upstream_pool_requests_retried_total`: requests sent once more on a new connection,
  because a kept-alive connection was closed before the response. A few are normal, many point to
  the same timeout mismatch.

Renamed, so that the pool metrics are listed together: `sensepitch_upstream_connections*` are now
`sensepitch_upstream_pool_connections*`, `sensepitch_upstream_idle_connections` is
`…_pool_connections_idle`, `…_idle_closed_total` is `…_pool_connections_closed_total` and now counts every close,
`…_connection_limit_total` is `…_pool_requests_rejected_total` and `…_retries_total` is
`…_pool_requests_retried_total`.

### `sensepitch_request_log_dropped_total{destination="..."}`

Request log records dropped because a destination could not keep up, by `destination`: `stdout`,
or the name of an OTLP destination. The request log is written by a thread of its own per
destination; when its queue (stdout) or a thread buffer (OTLP) is full, records are dropped
instead of stalling traffic. `sensepitch_request_log_queued{destination="..."}` shows the records
waiting to be written.

### `sensepitch_request_log_export_failed_total{destination="..."}`

Batches an OTLP destination gave up, because the log server rejected them in a way retrying
cannot fix, e.g. status 400. Their records are dropped. The first failure is also logged as an
error.

### `sensepitch_request_log_export_retries_total{destination="..."}` and `sensepitch_request_log_buffered_bytes{destination="..."}`

Failed attempts that are retried, e.g. while the log server is restarted, and the bytes of the
batches waiting to be sent. A rising `buffered_bytes` shows an outage being bridged; when it nears
`otlp.maxBufferedBytes`, records will be dropped.

### `sensepitch_request_log_sent_records_total{destination="..."}` and `sensepitch_request_log_sent_bytes_total{destination="..."}`

Records an OTLP destination sent successfully, and the bytes of their requests as on the wire,
i.e. compressed. Together with `dropped_total` this gives the share of records lost.

### `sensepitch_request_log_post_duration_seconds{destination="..."}`

Histogram of the duration of the requests an OTLP destination posts, from sending the request to
its response or failure, whatever the outcome. A slow log server shows here before its requests
time out (`otlp.timeoutMillis`, default 10 s) and the circuit breaker opens. The time a batch
waits before it is sent and the compression are not included.

### Circuit breaker metrics: `sensepitch_circuitbreaker_*{component="...",name="..."}`

Every remote the proxy protects with a circuit breaker reports the same metrics, with two labels:
`component`, what the breaker protects, and `name`, the instance. An OTLP destination's breaker
has `component="requestLog"` and the destination name as `name`, e.g. `name="otlp"` or
`name="victorialogs"`, the same value as the `destination` label of the request log metrics. The
basic names follow the resilience4j Micrometer binding, so its dashboards carry over with a prefix
rename.

| Metric | Type | Meaning |
|---|---|---|
| `_state{state}` | gauge | 1 for the current state, `closed`, `open`, `half_open` or `forced_open`, 0 for the others |
| `_calls_total{kind}` | counter | each call once: `successful`, `failed` (counts against the breaker, e.g. 503), `ignored` (a failure retrying cannot fix, e.g. 400), `not_permitted` (refused by the breaker) |
| `_transitions_total{from,to,reason}` | counter | each state change; the reason of a trip is the error code, otherwise `backoff_over`, `recovered`, `forced_open` or `forced_close` |
| `_errors_total{error}` | counter | failed and ignored calls by error code: `http_<status>`, `timeout`, `connect`, `io`, `unexpected` |
| `_consecutive_failures` | gauge | failures in a row, the backoff grows with them |
| `_start_time_seconds` | gauge | when the breaker was created, e.g. at startup or by a reload |
| `_last_trip_time_seconds` | gauge | when it last opened after being closed, 0 if never |
| `_last_restart_time_seconds` | gauge | when it last closed again after a trip, 0 if never |

The breaker counts consecutive failures with an exponential backoff, it has no sliding window, so
there is no failure rate. The gauges of a breaker disappear when its destination is removed, the
counters keep their values.

````promql
sensepitch_circuitbreaker_state{state="open"} == 1                     # open breakers
# dropped records of the destinations whose breaker is open
sensepitch_request_log_dropped_total and on (destination)
  label_replace(sensepitch_circuitbreaker_state{component="requestLog",state="open"} == 1,
                "destination", "$1", "name", "(.*)")
increase(sensepitch_circuitbreaker_transitions_total{to="open"}[1h])   # trips per hour
topk(1, increase(sensepitch_circuitbreaker_errors_total[15m]))         # the current error
````

## Put Sensepitch Edge in front of NGINX

Assuming your existing inbound reverse proxy is NGINX, here is an example how to augment
your NGINX configuration.

## Admission configuration

### Bypass for webhook calls

Example Stipe
- post uri: POST /module/stripe_official/webhook
- user agent: Stripe/1.0 (+https://stripe.com/docs/webhooks)
- IP: 54.187.174.169

Example Paypal
- post uri: POST /module/paypal/webhookhandler
- user agent: PayPal/AUHR-1.0-1
- IP: 173.0.81.140

Without admission cookie or bypass, the deflector answers only GET with the challenge page. Any
other method, e.g. a webhook POST, gets an empty 403 and counts as `method_rejected`, so webhooks
need a bypass.

Each `tokenGenerators` entry has a `scheme`. `legacy`, the default, issues the challenge and
admission token as before: the challenge is the time, the token random. `v1` signs the challenge
and derives the admission token from it, so a solved challenge yields one admission on every node,
however often it is answered; see [admission-replay.md](doc/design/admission-replay.md). A `v1`
generator needs a prefix of `[0-9A-Za-z]`. The prefix, a single character, selects the generator
that checks a challenge or token. Changed on 2026-12-14: the configuration is refused when the
deflector has no `tokenGenerators` entry, when an entry has no prefix or a prefix longer than one
character, or when two entries have the same prefix. Before, only the first character of a longer
prefix was used, so `prefix: Xy` acted as `X`, and two entries starting with the same character
silently replaced each other; a missing list or a missing `legacy` prefix failed at startup with
a `NullPointerException`. The first generator issues the challenges, so switching is a key rotation:

````yaml
protection:
  deflector:
    tokenGenerators:
      - prefix: V
        scheme: v1
        secret:
          file: /etc/sensepitch-edge/secrets/admission-v1
      - prefix: X
        secret:
          file: /etc/sensepitch-edge/secrets/admission
````

Add the `v1` entry behind the old one on every node first, then move it to the front; remove the
old entry after `admissionMaxAgeMillis`, when its admissions have expired. From the switch on, the
answer to a page loaded before gets 400 and the browser solves the new page. New on 2026-12-01,
for both schemes: the challenge page carries no challenge, the script reads it from the
`sensepitch-ch` cookie, which is no longer HttpOnly and lives 300 seconds instead of 30 days; a
browser that does not store it gets the message to enable cookies. The challenge is checked with
the same clock as the admission. A `hashTargetPrefix` that is not 0 to 64 lowercase hex digits
`[0-9a-f]` is now rejected when the configuration is loaded; before, it loaded, and no visitor
could solve the challenge.

### Bypass for images

A client without admission cookie, e.g. a site or a mail embedding a product image, or an image
bot that is not a known crawler, gets the challenge page instead of an image. `bypass.uris`
matches only exact URIs and prefixes (`/img/*`). `bypass.uriRegexps`, new on 2026-12-12, in the
`bypass` block of the protection and of the deflector, lets a request through if a regular
expression matches its whole path: the request target before `?`, as sent, not decoded. The bypass
reason is `config-uri-match`, as for `uris`. An invalid expression rejects the configuration.
Example for the image URLs of PrestaShop 8:

````yaml
protection:
  deflector:
    bypass:
      uriRegexps:
        - '/[0-9]+(-[\w-]*)?/[\w-]+\.(jpe?g|webp|png|avif)'
        - '/c/[0-9]+-[\w-]+/[\w-]+\.(jpe?g|webp|png|avif)'
        - '/c/[a-zA-Z_-]+(-[0-9]+)?/[\w-]+\.(jpe?g|webp|png|avif)'
        - '/img/[\w/-]+\.(jpe?g|webp|png|avif|gif|svg)'
````

The first three follow the rewrite rules for product and category images that PrestaShop writes
into the shop's `.htaccess`, see `Tools::generateHtaccess()` in
[PrestaShop 8.2.x](https://github.com/PrestaShop/PrestaShop/blob/8.2.x/classes/Tools.php). They
are stricter where a rule allows `.` or `/` in a part (`.+`), so they hold even where the shop's
`.htaccess` differs; compare them with the image rules there. The last one, optional, is the
image directory itself (logos, manufacturers, suppliers), served without a rewrite. Single quotes
keep the backslash in YAML. Keep the expression strict: a loose one like `.*\.jpg`
also lets `/index.php/x.jpg` through, which a PHP upstream runs as `index.php` (`PATH_INFO`), so
the page is served without the challenge. A suffix in `uris` (`*.jpg`) is refused, express it
as an expression.

### Crawler IP lists

Known crawlers bypass the protection by their address or by their `User-Agent`, see
`sensepitch.protection.bypass`; a request without a `User-Agent` never does. The address is
checked first: a request whose address and `User-Agent` both match is bypassed as
`crawler-ip-match`, since anyone can send a crawler's `User-Agent`. The IP lists come from the
release of [Sensepitch Known Crawlers](https://github.com/sensepitch/sensepitch-known-crawlers),
its zip files in a directory, one per tier:

```yaml
ipLookup:
  knownCrawlers:
    directory: /var/lib/sensepitch/known-crawlers
protection:
  deflector:
    detectCrawler:
      admittedTierLevel: 1
      excludeTypes: [ai-training-crawler]
```

- `ipLookup.knownCrawlers.directory`: the release's zip files; without `ipLookup.knownCrawlers`
  and with a scratch directory, configured or the default, the edge downloads them itself, see
  [Downloads into the scratch directory](#downloads-into-the-scratch-directory). Other files,
  e.g. a zip being written under a temporary name, are ignored. A zip added, removed or renamed into place reloads
  the configuration, see [Configuration reload](#configuration-reload). A missing directory, one
  without zip files, a broken zip, one of an unknown format version or with a vendor, list name or
  type that is not visible ASCII without whitespace, `,` or `/` refuses the start; a reload with
  it is rejected, counted in `sensepitch_known_crawlers_rejected_total`, and the active lists
  stay.
- `detectCrawler.admittedTierLevel`: lists and `User-Agent` entries of tier 1, the most
  trustworthy, up to this tier are admitted; default 1.
- `detectCrawler.excludeTypes`: types (the `tags` of the release, the `types` of an entry); a
  list or entry with one of them is not admitted; default none.

The deflector has one crawler detection: `protection.deflector.detectCrawler`, or
`protection.deflector.bypass.detectCrawler` when the deflector has a `bypass` block. Setting both
is refused at startup and on reload. A `bypass` block without either uses the defaults; without a
`bypass` block and without `detectCrawler` the deflector detects no crawlers. Before 2026-11-29 a
`bypass` block, e.g. only `uris`, added a second detection with the defaults, which let every tier
1 list through regardless of `excludeTypes`, and both keys were accepted, each admitting on its
own. With the same configuration, an excluded tier 1 list now gets the challenge.

The IP lookup reports the most relevant list the address matches: the lowest tier, then vendor
and list name in alphabetical order. Only this list decides the IP bypass: if it is not admitted,
the address gets no IP bypass, even if it also matches a less relevant list that would be; a
listed `User-Agent` can still bypass, see below.

A request carries one known crawler: the list of the address, or the `User-Agent` entry that let
it through instead, or the matched entry if the address matches no list. It is sent to the
upstream in the `Sp-Crawler-*` headers and logged in the `sensepitch.crawler.*` fields, admitted
or not, with how it matched in `Sp-Crawler-Match` and `sensepitch.crawler.match`: `ip`,
`ua-exact`, `ua-prefix`, `ua-fragment` or `ua-regexp`. Whether the request was let through shows
in `sensepitch.protection.bypass` and `Sp-Traffic-Type`. The deflector counts these requests,
admitted or not, in `sensepitch_crawler_requests_total`. The `User-Agent` is only checked by the
deflector of a protected site, for a request without a valid admission cookie; otherwise only the
list of the address is reported.

Without `ipLookup.knownCrawlers` the edge logs a warning at startup and detects crawlers
only by their `User-Agent`. IP crawler detection needs `ipLookup`, a block without databases is enough.

The built-in `User-Agent` list leaves out the crawlers that are in the release, of every tier,
e.g. Googlebot, bingbot, Applebot, GPTBot, ClaudeBot, AhrefsBot: they are let through only by
their address. Without the release, or with their tier above `admittedTierLevel` (GPTBot,
AhrefsBot, Barkrowler and Geedo are tier 2 or 3), they get the challenge.

The built-in `User-Agent` list is in `src/main/resources/crawlers/`, one file
`<operator>/<bot>.yaml` per crawler. The directory is the crawler operator, the party responsible
for the client that sends the request, e.g. `meta` or `x`; `user` for a client a user runs on
their own device, e.g. `user/whatsapp`. Crawler operator and bot are reported like vendor and
list name of the release:

```yaml
tier: 1                  # required, admitted like a list of the release
types: [preview]         # optional
info_url: https://developers.facebook.com/docs/sharing/webmasters/web-crawlers/  # optional
prefix: "facebookexternalhit/"
require_asn: 32934       # optional, the entry matches only from this autonomous system
verification:            # optional, how else the operator lets a site verify the crawler
  reverse_dns: [example.com]               # forward-confirmed reverse DNS
  web_bot_auth: "https://crawler.example"  # Signature-Agent of Web Bot Auth
  header: CRAWLER-IDENT                    # a header with an ident arranged with the operator
```

`info_url` links the operator's documentation, `verification` records what it documents
besides the `User-Agent`. Both are not evaluated yet, a `User-Agent` match is not verified.

`require_asn` is evaluated: the entry matches only if the ASN of the client address, from the
IPinfo or GeoIP2 lookup, equals it; with another ASN, or an unknown one, e.g. without an ASN
database, the entry is passed over as if it did not exist. The built-in Meta entries require
AS32934, so without an ASN database facebookexternalhit gets the challenge.

An entry has at least one way to match, tried in this order, the first match decides, admitted
or not:

- `agent`: the complete `User-Agent`, exactly
- `prefix`: the start of the `User-Agent`; of several, the longest
- `fragment`: contained in the `User-Agent`, must contain `http`
- `regexp`: a Java regular expression found in the `User-Agent`. It is tried against every
  `User-Agent` nothing else matched, ordinary browsers included, so keep it cheap and free of
  catastrophic backtracking.

Of several fragments or regexps, the one of the most relevant entry is tried first: the lowest
tier, then crawler operator and bot. The built-in entries are of tier 1 (link previews, large search
engines, price comparison), 2 (SEO tools, Meta's crawlers other than the link preview, PetalBot,
Baiduspider, AI search) or 3 (small or data harvesting bots, fetchers any customer of a platform
can direct); with the default `admittedTierLevel` only tier 1 is let through.

An own list in the same layout is added with `detectCrawler.crawlerDirectory`; its entries replace
built-in ones of the same crawler operator and bot, and `detectCrawler.disableBuiltinDatabase: true`
leaves out the built-in list. Any other file in the directory, an unknown key, an entry without
`tier` or way to match, an invalid regexp, an `info_url` that is no `http` or `https` URL, a
`verification` value that is not usable as written, a `require_asn` below 1, a name or type that is not visible ASCII without
whitespace, `,` or `/`, or two entries matching the same way with the same value refuse the
start. The directory is read at startup and on a reload, it is not watched.

Upgrading from a release before 2026-12-07: the `User-Agent`s of Googlebot, bingbot, Applebot,
ChatGPT-User, OAI-SearchBot, GPTBot, ClaudeBot, PerplexityBot, AhrefsBot, Barkrowler,
GeedoProductSearch and CensysInspect no longer bypass the protection. To keep the tier 2 and 3
crawlers among them, raise `detectCrawler.admittedTierLevel`.
Since 2026-12-09 Bytespider is in the release (tier 3) and no longer recognized by its
`User-Agent`.
`detectCrawler.crawlerTsv` is replaced by `detectCrawler.crawlerDirectory`: convert the rows of
an own TSV into one file `<operator>/<bot>.yaml` each, with a `tier`, `agent-match` as
`agent` and `fragment-agent-match` as `fragment`. The built-in entries of tier 2 and 3 (SEO tools,
small bots) get the challenge with the default `admittedTierLevel: 1`;
`excludeTypes` applies to `User-Agent` entries too. A `User-Agent` entry that lets a request
through is reported in the `Sp-Crawler-*` headers, the `sensepitch.crawler.*` fields and
`sensepitch_crawler_requests_total` instead of a list of the address that is not admitted; the
counter has the new label `match`, select `match="ip"` for the former series.

Upgrading: earlier releases used IP lists of Google and Amazon embedded in the jar when
`ipLookup.knownCrawlers` was not set, with crawler names like `google/googlebot`. They are
removed. To keep detecting crawlers by their address, download the release's zips and set
`ipLookup.knownCrawlers.directory`; the crawler is then named by the vendor and list name of the
release.

Upgrading from the release with `ipLookup.knownCrawlers.admittedTierLevel` and `excludeTypes`:
move both keys to `detectCrawler` of the protection (`protection.deflector.detectCrawler` or
`protection.deflector.bypass.detectCrawler`, also of a site); the old keys are rejected as
unknown. `Sp-Ip-Traits` and the request log field `sensepitch.ip_traits` are removed: read the
crawler from `Sp-Crawler-Vendor` and `Sp-Crawler-List` or `sensepitch.crawler.vendor` and
`sensepitch.crawler.list` instead of `crawler=<vendor>/<list name>`, the country and ASN from
`Sp-Country` and `Sp-Asn`. A client sending `Sp-Ip-Traits` is still stripped of it, like of every
`Sp-` header. The former `crawler-not-admitted` trait has no successor: the crawler headers name
the list whether it is admitted or not. Only the most relevant list is admitted or not; before,
the first admitted of all matching lists bypassed.

### Downloads into the scratch directory

The edge downloads the crawler release and the IPinfo Lite database itself into a writable
scratch directory and keeps them current. `process.scratchDirectory` names it; it defaults to
`$HOME/.cache/sensepitch` if that directory is writable or can be created, it is created with the
first download. Without a scratch directory, or with `process.disableAutomaticDownloads: true`,
nothing is downloaded.

```yaml
process:
  scratchDirectory: /var/lib/sensepitch
ipLookup:
  ipInfo:
    token:
      file: /etc/sensepitch-edge/secrets/ipinfo-token
```

- The crawler release is downloaded when `ipLookup.knownCrawlers` is not set, from
  `https://data.sensepitch.org/sensepitch-known-crawlers-tier<1-3>.zip` into
  `<scratchDirectory>/known-crawlers`. It needs no credentials, the scratch directory alone
  turns it on, also without `ipLookup`.
- The IPinfo Lite database is downloaded with `ipLookup.ipInfo.token`, a [secret](#secrets) with
  the token of an IPinfo account, to `<scratchDirectory>/ipinfo_lite.mmdb`. The token needs a
  scratch directory and automatic downloads, and `ipLookup.ipInfo.path` must not name another
  file. An `ipLookup.ipInfo` block without `path` and `token` is refused. Before 2026-12-02 the
  keys were `ipLookup.ipInfoPath` and `ipLookup.ipInfoToken`; they are refused now, move them
  into `ipLookup.ipInfo` as `path` and `token`. IPinfo allows ten
  downloads per day and IP address: several instances behind one NAT address share them. The
  data is licensed CC BY-SA 4.0, credit IPinfo as the source.
- A configured `ipLookup.knownCrawlers.directory` or `ipLookup.ipInfo.path` is read as before and
  not downloaded, for data downloaded another way.
- At the start a copy in the scratch directory is used, so a restart needs no network. The
  start does not wait for a download: a missing copy is logged as a warning
  (`Copy missing: ipinfo in …, downloading it automatically`), the edge starts without the data
  (crawlers detected by their `User-Agent` only, no country and ASN from IPinfo), and `/readyz`
  answers `503 Downloads incomplete: <sources>` while the copy is downloaded in the background.
  A failed download is retried within a minute, then up to once an hour. The copy is read as
  soon as it arrives, also with the configuration from environment variables. A reload that adds
  a source does the same.
- The copies are refreshed on a thread of their own, every 11 hours plus up to one hour after
  the last successful check. The times of the last check and the last update of each source are
  kept in `<scratchDirectory>/<source>.state.json`, so a restart keeps the schedule and the
  metrics below; without that file the first refresh comes within an hour of the start. The
  crawler zips are requested with `If-Modified-Since`;
  for IPinfo the edge asks the checksum endpoint first and downloads only a changed database. A
  new file is written under a temporary name, checked (a zip the reader refuses, a database the
  MaxMind reader cannot open) and renamed into place, which reloads the configuration; the
  crawler release is replaced as a whole, its new tiers only after all of them arrived, see
  [Configuration reload](#configuration-reload); with the configuration from environment
  variables there is no reload, a new copy is read at the next start.
- A failed download keeps the active copy, is retried within 1, 2 and 4 minutes, then at the
  next interval, and is counted in `sensepitch_download_failures_total`. A successful one is
  logged and recorded in `sensepitch_download_last_check_timestamp_seconds` and, with a new copy,
  `sensepitch_download_last_update_timestamp_seconds`.
- The edge needs egress to `data.sensepitch.org`, and for IPinfo to `ipinfo.io` and the hosts it
  redirects to (`dl.assets.ipinfo.io`, `dl.ipinfo.io`, `storage.googleapis.com`); an egress proxy
  is not supported.

Upgrading: since 2026-12-02 an edge on a host with a writable `$HOME` downloads the crawler
release when `ipLookup.knownCrawlers` is not configured, and detects crawlers by their address,
so the lists admitted by `detectCrawler` bypass the protection; it needs egress to
`data.sensepitch.org`. Before, without `ipLookup.knownCrawlers`, crawlers were detected by their
`User-Agent` only. Set `process.disableAutomaticDownloads: true` to keep that. The container
image has no writable home, and the chart mounts the root file system read-only, so neither
downloads without a configured `process.scratchDirectory`.

Upgrading: since 2026-12-02 the start and a reload no longer wait for a download, and a failed
first download no longer stops the start or rejects a reload, also for the IPinfo database and a
configured `process.scratchDirectory`. The edge serves without the data, and with `admin`
configured `/readyz` answers `503` until every download is in place, so a deployment that probes
it routes no traffic to the edge before.


## Headers sent to the upstream

The edge adds these request headers for the upstream. They all start with `Sp-`, short like
Cloudflare's `Cf-*`. Any incoming header starting with `Sp-` (case insensitive) is removed first, so
a client cannot pretend to be a crawler or human traffic.

| Header | Content | Switched off by |
|---|---|---|
| `X-Forwarded-For`, `X-Forwarded-Proto` | the client address and `https`, replacing what the client sent | always sent |
| `Sp-Traffic-Type` | `human`: valid admission cookie or accepted challenge answer; `bot`: crawler bypass by admitted IP list or User-Agent; `unknown`: a configured bypass. Absent if no protection handled the request | always sent |
| `Sp-Ingress-Pattern` | the configured wildcard when the host matched one | always sent |
| `Sp-Admission-Token` | the validated admission token | `upstreamHeaders.admission` |
| `Sp-Admission-Original-Token`, `Sp-Admission-Revisits` | the original admission token and revisit count from verified admission history | `upstreamHeaders.admission` |
| `Sp-Protection-Bypass` | reason the protection was bypassed, see `sensepitch.protection.bypass` | `upstreamHeaders.admission` |
| `Sp-Country`, `Sp-Asn` | ISO country code and autonomous system number of the client address, if the IP lookup knows it | `upstreamHeaders.location` |
| `Sp-Crawler-Vendor`, `Sp-Crawler-List`, `Sp-Crawler-Tier` | the most relevant [known crawler](#crawler-ip-lists) whose list holds the client address, admitted or not, e.g. `example-search`, `crawler`, `1`. Absent if it matches none | `upstreamHeaders.crawler` |
| `Sp-Crawler-Types` | the types of that list, comma separated, e.g. `search-engine-crawler, seo-tool`. Absent if the list has none | `upstreamHeaders.crawler` |
| `Sp-Crawler-Match` | how the crawler was recognized: `ip`, or `ua-exact`, `ua-prefix`, `ua-fragment`, `ua-regexp` when a [`User-Agent` entry](#crawler-ip-lists) let the request through instead, or matched while the address matches no list; the other `Sp-Crawler-*` headers then name the entry, its crawler operator as vendor and its bot as list | `upstreamHeaders.crawler` |
| `Sp-Ja4`, `Sp-Ja4-Raw` | JA4 TLS fingerprint, if enabled, the raw one only if configured | opt-in, `fingerprint.ja4` |
| `Sp-Fingerprint-Sp1`, `Sp-Fingerprint-Sp1-Raw` | fingerprint of the request headers, version 1, if `fingerprint.sp1.enable` is set, the raw one only with `fingerprint.sp1.raw`, see [Fingerprinting](#fingerprinting) | opt-in, `fingerprint.sp1` |

The groups `location`, `crawler` and `admission` are sent by default. An upstream that does not
use a group can switch it off, which saves header lines and bytes on every forwarded request:

````yaml
upstreamHeaders:
  crawler:
    disabled: true   # default false
  location:
    disabled: true   # default false
  admission:
    disabled: false  # default
````

Only the header is left out: the edge still looks the values up, uses them for the protection,
e.g. to admit a known crawler, and the request log keeps its fields (`geo.country.iso_code`,
`sensepitch.client.asn`, `sensepitch.crawler.*`, `sensepitch.protection.admission_*` and
`sensepitch.protection.bypass`). A reload applies the setting to
the next request, also on an open connection. The choice of the groups is explained in
[upstream-headers-draft.md](doc/design/upstream-headers-draft.md).

New on 2026-11-30: `upstreamHeaders` switches off a header group. Without it every group is sent as
before, no change is needed.

Before, these headers were named `X-Sensepitch-Ja4`, `X-Sensepitch-Ja4-Raw`,
`X-Sensepitch-Ip-Traits`, `X-Sensepitch-Country`, `X-Sensepitch-Asn`,
`X-Senseptich-Admission-Bypass` and `sensepitch-token`. `Sp-Traffic-Type` replaces
`sensepitch-flavor` (`user`, `crawler`, `deflect`).

The hop-by-hop headers of the client (`Connection`, the headers it names, `Keep-Alive`,
`Proxy-Connection`, `TE`, `Trailer`, `Upgrade`) are not sent to the upstream, and those of the
upstream not to the client. A `Connection` option that names `Content-Length`,
`Transfer-Encoding` or `Host` is ignored, the header is kept.

Fixed on 2026-12-01: before, such an option removed the header while the body was still
forwarded, so the upstream read the body of a request as a request of its own on the pooled
connection (request smuggling), and a client could not tell where the body of a response ended.
Nothing to migrate.

## Headers sent to the client

Every HTTPS response carries `Strict-Transport-Security: max-age=31536000` (one year, without
`includeSubDomains` and `preload`), unless the upstream sent its own policy, which is kept, also
`max-age=0`. It is not configurable, see "HSTS always, not configurable" in
[encrypted-transport.md](doc/design/encrypted-transport.md). The redirect of the plain HTTP
listener carries none, RFC 6797 forbids it over plain HTTP.

Before 2026-11-29 only forwarded and configured static responses carried HSTS; the responses
the edge generates itself, e.g. the protection challenge, fallback and error pages, the answers
to an unserviced host and timeouts, carry it now too.

## Fingerprinting

Client fingerprints help to detect a client that claims to be a browser it is not. They are not
meant to tell users apart, see [browser fingerprinting](doc/design/browser-fingerprinting.md).
All settings are in one block, off by default; a reload applies them, JA4 to new connections:

```yaml
fingerprint:
  ja4:
    enable: true     # JA4 TLS fingerprint: Sp-Ja4, sensepitch.tls.client.ja4
    raw: false       # also Sp-Ja4-Raw
  sp1:
    enable: true     # request header fingerprint, version 1: Sp-Fingerprint-Sp1,
                     # sensepitch.request.fingerprint.sp1
    raw: false       # also Sp-Fingerprint-Sp1-Raw, the unhashed input
  sampleHeadersInterval: 0
```

- **`sp1`:** a hash over the request header names in the order and spelling the client sent them
  and the values of headers that a browser build always sends the same, without cookies, language
  or the `User-Agent` value. The version is in the name: a changed algorithm gets new names
  (`sp2`), so values of different versions are never mixed.
- **`sampleHeadersInterval`:** `0` (off) by default. If positive, about one in this many requests,
  picked at random, also logs its request headers as `sensepitch.request.sample_headers`,
  `Name: value` in the order and spelling the client sent them, to study what identifies a
  client. `Cookie`, `Authorization`, `Proxy-Authorization`, `traceparent` and `X-Forwarded-*`
  are left out. All JSON and OTLP destinations log the sample of the same requests, the plain
  text format none. Must not be negative.

Before, these were `ja4.enable`, `ja4.raw` and the per destination
`requestLog.destinations[].sampleHeadersInterval`; a configuration with the old keys is rejected
at startup.

## Fallback / maintenance pages

If the upstream returns `503` or `500`, or the streamed response head arrives with one of those
statuses, Sensepitch Edge can serve a page or redirect instead of forwarding the upstream error.
This is configured under `fallback:`, either globally or per site:

````yaml
fallback:
  unavailableResponse:
    file: /etc/sensepitch/unavailable.html
    contentType: text/html; charset=UTF-8
  errorResponse:
    text: "Something is broken, please try again later"
sites:
  www.example.com:
  www.example.de:
    fallback:
      unavailableResponse:
        text: "Kaputt, versuch es später nochmal."
````

See `FallbackConfig` and `ResponseConfig` for the slot semantics, the page/redirect shape, and how
global and per-site config is layered.

A replaced response is logged with `sensepitch.response.source` `fallback` and the replaced status
in `sensepitch.upstream.status`, and counted in
`sensepitch_fallback_responses_total{ingress,upstream_status}`. A fallback page with its own status
that is no server error, e.g. `200` or a redirect, hides the problem from the status codes, so its
first occurrence per ingress and upstream status is also logged at warning.

Before, the replacement was the request outcome `fallback`, and a request the edge answered
itself had the outcome `edge_response`. Both are `completed` now (or how the request ended
otherwise, e.g. `client_aborted`), with the source in `sensepitch.response.source`.

## Upstream routing

A site routes to its `upstream` by default. Under `paths:`, other upstreams can be selected by
request path prefix or exact path; an exact path wins, otherwise the longest matching prefix wins,
regardless of configuration order.
`overrides:` replace the whole routing (`upstream` and `paths`) when a cookie with the given name
is present, e.g. to switch on a complete beta setup. An override needs its own `upstream`;
the site's `upstream` and `paths` are not inherited. If several override cookies are present, the
first override in the list wins.

Instead of an `upstream`, a path can have a fixed `response`, e.g. to block a path with 404. The
site's protection still applies:

````yaml
sites:
  www.example.com:
    upstream: { target: shop:8080 }
    paths:
      /bo/*:
        response:
          status: 404
          text: Not Found
````

A page `response` can also serve a `file` instead of `text`. Its `contentType` defaults to
`text/html; charset=UTF-8`. A file location with `classpath:` or `file:` uses exactly that source;
a location without scheme is looked up on the filesystem first (relative paths against the working
directory, so better use absolute paths when running as a service), then on the classpath. The
file is read at startup and on each configuration reload, a missing file is a configuration error. The same applies to `file`
in fallback pages. A configured response is sent as is, also with status 500 or 503; it is not
replaced by the fallback page.

````yaml
sites:
  www.example.com:
    upstream: { target: shop:8080 }
    paths:
      /maintenance:
        response:
          status: 503
          file: /etc/sensepitch/maintenance.html
````

Paths ending with `*` are prefixes: `/bo/*` does not match `/bo` itself, `/bo*` matches `/bo` but
also `/books`. Paths without `*` match exactly, ignoring the query string: `/bo` matches `/bo` and
`/bo?x=1`, but not `/bo/` or `/books`. To cover `/bo` and everything below, configure both `/bo`
and `/bo/*`.

A `response` can set `cookies`, e.g. to switch an override on and off without an upstream:

````yaml
sites:
  www.example.com:
    upstream: { target: shop:8080 }
    paths:
      /beta/on/*:
        response:
          location: /
          cookies:
            - name: beta
              maxAge: 2592000
      /beta/off/*:
        response:
          location: /
          cookies:
            - name: beta
              delete: true
    overrides:
      - whenCookie: beta
        upstream: { target: shop-beta:8080 }
````

Cookie attributes: `name` (mandatory), `value` (default `1`), `maxAge` in seconds (default: session
cookie), `delete` (sends `Max-Age=0`), `path` (default `/`), `domain` (default: host-only) and
`sameSite` (`Strict`, `Lax` or `None`, default `Lax`). Cookies are always `Secure` and `HttpOnly`.

Upstreams can be defined globally under `upstreams:` and referenced by name with `ref:`.

````yaml
upstreams:
  api:
    target: api:8080
  api-beta:
    target: api-beta:8080
sites:
  www.example.com:
    upstream:
      target: shop:8080
    paths:
      /api/*:
        upstream: { ref: api }
      /api/v2/*:
        upstream: { target: api-v2:8080 }
    overrides:
      - whenCookie: beta
        upstream:
          target: shop-beta:8080
        paths:
          /api/*:
            upstream: { ref: api-beta }
````

| Request | Upstream |
|---|---|
| `/products` | `shop` |
| `/api/x` | `api` |
| `/api/v2/x` | `api-v2` |
| `/products` with cookie `beta` | `shop-beta` |
| `/api/v2/x` with cookie `beta` | `api-beta` |

### Upstream connections

Connections to an upstream are kept open after a response and reused for the next requests
(HTTP/1.1 keep-alive). Each event loop keeps its own idle connections and closes one after
`idleTimeoutMillis` without a request; after a burst, the connections no longer needed are closed
this way. Keep that time below the
keep-alive timeout of the upstream server, otherwise the server closes connections just as the edge
sends a request on them. Before, every request opened its own connection, which limited a host
to about 470 requests per second per upstream address, see
[performance-test/runs/2026-11-27-upstream-event-loop](performance-test/runs/2026-11-27-upstream-event-loop/README.md).

````yaml
upstreams:
  api:
    target: api:8080
    connectionPool:
      disabled: false         # default; true opens a connection per request
      idleTimeoutMillis: 4000 # default
      maxConnections: 10000   # default, all connections to this upstream
````

`maxConnections` limits all connections to the upstream, open, idle and connecting, so the edge
does not run out of local ports and does not overwhelm the upstream. The event loops share it
evenly: each may open `maxConnections` divided by the number of event loops, rounded down. A
request that needs a further connection is answered with `503` and the outcome
`upstream_connection_limit`; there is no queue. The limit applies also with `disabled: true`.

- The headers that only apply to the client connection (`Connection` and the headers it names,
  `Keep-Alive`, `Proxy-Connection`, `Upgrade`, `TE`, `Trailer`) are not forwarded to the upstream;
  a client's `Connection: close` does not close the upstream connection. Before, they were
  forwarded.
- If an upstream closes a kept-alive connection just as a request is sent on it, a request with
  the method GET, HEAD, OPTIONS, TRACE, PUT or DELETE and without a body is sent once more on a new
  connection. Other requests get a `502`, as before.
- A connection is reused only after a complete response that allows keep-alive; after an error, a
  timeout or a client that left, it is closed.

The design is in [doc/design/upstream-connection-pool.md](doc/design/upstream-connection-pool.md).

### Several sites for one host

Quote wildcard hosts in YAML, for example `"*.example.com"`. The wildcard matches one DNS
label, so it serves `shop.example.com` and excludes both `example.com` and `a.b.example.com`.
An exact host takes precedence across all paths. Upstreams receive the normalized concrete
`Host` header. For a wildcard match, the edge sets `Sp-Ingress-Pattern` to the configured pattern
and uses it for the ingress metric label.

Supply a certificate whose subject alternative names cover the requested hosts. Set
`listen.ssl` for a shared certificate or use `listen.snis` with the wildcard as the host
to select its certificate. An exact SNI entry takes precedence. With `listen.letsEncrypt`,
`*.example.com` reads `privkey.pem` and `fullchain.pem` from the `example.com` directory
under `letsEncryptPrefix`. Until its files are there, the wildcard's hosts get the default
certificate, see [Configuration reload](#configuration-reload).

The site key is the host, unless the site sets `host`. Several sites can share a host and split
it by `uri` prefix, e.g. to give a part of the host its own protection or fallback, which `paths`
cannot do. The longest matching prefix selects the site, independent of the configuration order. A
site without `uri` (or with `*` or `/*`) gets every request no other site of the host matches;
without such a site, those requests get a 404. Two sites with the same host and `uri` are a
configuration error.

````yaml
sites:
  shop:
    host: www.example.com
    upstream: { target: shop:8080 }
  api:
    host: www.example.com
    uri: /api/*
    protection: { disable: true }
    upstream: { target: api:8080 }
````

## Configuration reload

A YAML configuration file is reloaded without a restart if its last non-empty line is the end
marker `#END`:

````yaml
sites:
  example.com:
    upstream:
      target: "127.0.0.1:8080"
#END
````

The marker shows that the file was written completely. A file read in the middle of writing is
often still valid YAML, but lacks sites or routes at the end. Without the marker the file is not
reloaded, so adding the marker enables live reload. Starting the proxy does not need it.

- **Triggers:** a change of the file content, detected right away by watching the file's
  directory, a change of a file the configuration read, and `POST /reload` on the admin endpoint
  (see below). The files the configuration read are the TLS keys and certificates, secret files
  (see Secrets), response and fallback pages, the IP databases and the known crawler zips; their
  directories are watched as well, so a certificate renewed by cert-manager or Let's Encrypt, a
  rotated Kubernetes Secret or a new crawler zip is picked up without touching the configuration
  file. A missing file does not trigger a reload, it may be in the middle of a replacement; a
  removed crawler zip does. A directory created later, e.g. the Let's Encrypt directory of a host
  added to `listen.hosts` before its certificate, is picked up too: until it exists, its nearest
  existing ancestor is watched. Such an ancestor, e.g. `/etc`, may wake the watcher more often;
  each event only checks the configuration's hash and the files' fingerprints. The admin endpoint
  also reloads when nothing changed.
- **What is reloaded:** sites, upstreams, protection, fallback, `unservicedHost`, `listen.hosts`,
  certificates (`listen.ssl`, `snis`, Let's Encrypt), `ipLookup`, `upstreamHeaders` and
  `requestLog`. The IP lookup
  databases are only read again if `ipLookup`, a database file or a known crawler zip changed,
  e.g. by a download into the scratch directory;
  the known crawler lists (`ipLookup.knownCrawlers`) are read again with them.
  Upstreams with unchanged configuration are kept. Request log destinations with unchanged name,
  settings and secret files are kept, with their buffered records. A changed or removed OTLP
  destination keeps sending what it buffered to its own endpoint in the background, without delaying the reload. Each event loop writes an end marker
  into it after the switch, so a record logged just before the switch is sent as well. It ends
  when everything is sent, or dropped after `otlp.maximumUnsentLogAgeMillis` during an outage.
- **Restart needed:** changes of `listen.address`, `listen.httpsPort`, `listen.httpPort`,
  `listen.redirectHttpsPort`, `listen.quic`, `listen.connection` (the timeouts, limits and the
  linger bounds `lingerIdleSeconds`, `lingerTotalSeconds`, `lingerMaxBytes`), `metrics` and
  `traceContext` are
  logged as a warning and ignored. A
  changed `fingerprint` applies, JA4 to new connections.
- **Invalid configuration:** the error is logged and the active configuration stays. The files
  the rejected configuration tried to read are watched as well, a missing one too, so fixing or
  creating such a file, e.g. a certificate written in two steps, retries the reload without
  touching the configuration file. A key that does not belong to its certificate is invalid
  too: each newly loaded TLS key and certificate pair must pass a handshake in memory. A value a
  setting refuses is reported with the setting's record, the line of its block and the reason, e.g.
  `Invalid ConnectionConfig in line 3: maxHeaderSize must be at least 1, was 0`, never with the
  value of another key; set by environment variables, the variable prefix replaces the line.
  Fixed on 2026-11-30: a value that cannot be read as its setting's type, e.g. `maxHeaderSize:
  8k`, a number out of range, an unknown word for a flag or a block where a single value
  belongs, is reported the same way, with the line of the value and without it, e.g. `Invalid
  ConnectionConfig in line 4: maxHeaderSize must be a whole number from -2147483648 to
  2147483647`. Before, the message repeated the value, which may be a secret, and named neither
  the setting nor the line. An unparsable number in an environment variable names the variable,
  `Env var SENSEPITCH_EDGE_..._MAX_HEADER_SIZE must be a whole number ...`. An unknown key names
  its line, `Unknown parameter in ConnectionPoolConfig in line 5: maxSize`. No migration step.
  Fixed on 2026-12-14: a flag in an environment variable takes the words of the YAML, `yes`,
  `no`, `true`, `false`, `on` or `off` in any case, and any other word is refused, `Env var
  SENSEPITCH_EDGE_..._DISABLED must be one of yes, no, true, false, on, off`. Before, only `true`
  switched a flag on, and `yes`, `on`, `1` or a typo was silently `false`. A setup that passes
  another word, e.g. `1` or `0`, no longer starts: write `true` or `false` instead. The kill
  switch `SENSEPITCH_EDGE_DISABLE_TRACE` takes the same words; it does not stop the start for
  another word but logs a warning and leaves tracing available, as before.
- **Known host without a certificate:** changed on 2026-11-30, with `listen.letsEncrypt` a known
  host (a site host or an entry of `listen.hosts`) whose `privkey.pem` or `fullchain.pem` does not
  exist can be loaded as long as a fallback TLS context is available. Without a matching SNI
  certificate, its TLS handshakes get the default certificate (`listen.ssl`, otherwise the first
  loaded host's). Clients may see a certificate error for that host until the files appear and the
  watcher reloads. Startup and reloads log a warning per such host, naming the missing file, and
  `sensepitch_tls_hosts_without_certificate` counts them. A file that exists but cannot be read
  or parsed is still refused, and so is a missing file of `listen.ssl` or a `listen.snis` entry.
  No migration step: a setup that started before still starts. A host can now be added before
  cert-manager or certbot wrote its certificate.
- **Log:** a reload logs the configuration changes as a diff, and added, changed or removed
  certificates with subject, serial and expiry.

Keep-alive connections use the new configuration from their next request on.

The startup log's `Configuration:` dump includes builder defaults and derived values such as
`requestLog.drainTimeoutMillis` and `otlp.maxBufferedBytes`. It can be loaded again after any
masked inline secrets are restored.

If an existing configuration uses explicit zero to select the default for
`process.shutdown.timeoutMillis`, `requestLog.drainTimeoutMillis`, or OTLP `timeoutMillis`,
`flushIntervalMillis`, `batchBytes`, `maxConcurrentRequests`, `maximumUnsentLogAgeMillis`,
`initialRetryDelayMillis`, or `maxRetryDelayMillis`, omit that key. Those settings now require
positive values when supplied.

### Secrets

A secret is configured as an object, either inline with `value` or with `file`, e.g. a mounted
Kubernetes Secret. Exactly one of the two is set. A file is read when the configuration is
applied and watched like the configuration file. One final line break (`\n` or `\r\n`), as
`echo` or an editor adds it, is removed; all other characters are kept, so moving an inline
secret to a file keeps its value. An empty secret, or one of whitespace only, is rejected: a
broken rotation keeps the last working secret active.

````yaml
protection:
  deflector:
    tokenGenerators:
      - prefix: X
        secret:
          file: /etc/sensepitch-edge/secrets/admission
````

As environment variables: `SENSEPITCH_EDGE_PROTECTION_DEFLECTOR_TOKEN_GENERATORS_0_SECRET_FILE`
or `..._SECRET_VALUE`. Secrets are `tokenGenerators[].secret` and
`requestLog.destinations[].otlp.secretHeaders[].secret`, see Destinations. The configuration dump
in the diagnostic log masks an inline `value`. The request log field `sensepitch.config.id` uses
this masked YAML. Rotating an inline value or replacing a secret file at the same path preserves
the id. On upgrade, configurations with resolved secrets receive a new id.

Earlier versions took the admission secret as a plain string, `secret: munich`. This form is
rejected now, write `secret: {value: munich}` or move it into a file.

### Admin endpoint

An optional HTTP endpoint for operators and scripts, like the Caddy admin API. It is started if
`admin` is configured; `admin: {}` uses the defaults, address `127.0.0.1` and port `9401`:

````yaml
admin:
  address: 127.0.0.1
  port: 9401
````

````
curl -X POST http://127.0.0.1:9401/reload
````

`/healthz` answers `200` while the admin server runs. `/readyz` answers `200` while not
shutting down, every [download into the scratch directory](#downloads-into-the-scratch-directory)
is in place, and at least one configured network upstream accepts a plain TCP connection (the
probe short-circuits on the first success), and `503` with the reason otherwise
(`Shutting down`, `Downloads incomplete: <sources>`, `No upstream available`); it does not wait
for the proxy listener to start. A configuration with only static-response sites has no network
upstream and is ready immediately.

`POST /reload` answers `200` if the configuration was applied, `422` with the reason if it was
rejected (invalid configuration, missing `#END`), and `409` if the configuration comes from
environment variables. The admin server binds to the loopback interface by default. It has no
authentication. Binding another address exposes its reload and breaker controls to that network.

The circuit breakers of the request log destinations can be controlled manually, to take a log
server out for maintenance:

````
curl -X POST http://127.0.0.1:9401/circuit-breakers/requestLog/otlp/open
curl -X POST http://127.0.0.1:9401/circuit-breakers/requestLog/otlp/close
````

`open` forces the breaker open: it refuses every request, and no backoff ends that state. `close`
releases it. A breaker forced open shows as `sensepitch_circuitbreaker_state{state="forced_open"}`.
`open` and `close` answer `200`, `close` answers `409` if the breaker is not forced open, and an
unknown breaker, e.g. after a reload renamed the destination, answers `404`. The component and
name are the `component` and `name` labels of `sensepitch_circuitbreaker_*`. URL-encode each label
as a path segment. The sender can pick up buffered records at the next flush after `close`.

## Shutdown

On `SIGTERM` the proxy shuts down gracefully, within `process.shutdown.timeoutMillis` (default
5000). It
ends as soon as everything is done, so with the default settings an idle proxy exits at once.

1. Readiness becomes false (`/readyz` answers `503`). The proxy keeps accepting and serving new
   and keep-alive requests for `process.shutdown.acceptGraceMillis` (default 0), then the
   listener closes.
2. Idle keep-alive connections are closed, as are connections of either listener that have not
   sent a complete request head yet. A response in flight gets `Connection: close`, and its
   connection is closed after it. A connection that is closed in stages after an answer to an
   incomplete request (see
   [connection management](#http-11-connection-management-with-keep-alive)) is closed at once,
   its answer was written; so is one whose answer completes later in the shutdown. Since
   2026-11-30.
3. The requests in flight may take the shutdown timeout minus the accept grace and
   `requestLog.drainTimeoutMillis`. Requests still running then are aborted and logged with
   status 499.
4. The event loops end, each writes its last request log records. The request log destinations
   send them, within the drain timeout.

````yaml
process:
  shutdown:
    timeoutMillis: 10000          # upper limit of the whole shutdown, including the grace
    acceptGraceMillis: 2000       # keep accepting after readiness turned false, default 0
requestLog:
  drainTimeoutMillis: 3000        # reserved for the request log, default a third of the above
````

Upgrading: before 2026-12-02 the two shutdown values were the top level keys
`shutdownTimeoutMillis` and `shutdownAcceptGraceMillis`; they are refused now, so an old
configuration does not start until they are moved. The environment variables are
`SENSEPITCH_EDGE_PROCESS_SHUTDOWN_TIMEOUT_MILLIS` and
`SENSEPITCH_EDGE_PROCESS_SHUTDOWN_ACCEPT_GRACE_MILLIS`; in the chart's values,
`config.process.shutdown.*`.

The example allows 2 seconds for routing updates, 5 seconds for the requests in flight and 3
seconds for the request log. The accept grace plus the drain timeout must fit into the shutdown
timeout. The shutdown and drain timeouts must be positive, and the accept grace must be zero
or positive.

A phase that runs out of time is logged at level `INFO` with what was left: the requests in
flight per upstream, or the request log records not sent per destination. Records not sent by
then are lost.

A configuration reload and the shutdown run one at a time: `SIGTERM` during a reload waits until
it is applied. File-backed applications close the file watcher and wait for its worker to exit
before stopping the proxy. Further reloads are rejected. The settings are read when the
shutdown starts, so a reload changes them.

Kubernetes removes the pod from the service endpoints at the same time as it sends `SIGTERM`, so
proxies and load balancers route to it for a moment longer; one probing `/readyz` notices the
`503` after its probe interval times the failure threshold. Set `acceptGraceMillis` to
cover that time. It works with any image, no `preStop` hook with a shell and `sleep` is needed;
it cannot guarantee that every client has stopped by then. Fit the whole `timeoutMillis`
into the grace period of the platform, e.g. `terminationGracePeriodSeconds`, with some margin.

## Request log (access log)

Each request is logged with its fields named after the
[OpenTelemetry semantic conventions](https://opentelemetry.io/docs/specs/semconv/) (checked
against version 1.45.0). The same names are used whatever the destination, so a query works for
the JSON lines on standard out and for the OTLP export alike.

By default the request log goes to standard out, one JSON object per line:

````json
{"timestamp":"2026-11-11T10:00:00.123Z","http.request.method":"GET",
 "server.address":"example.com","url.path":"/search","url.query":"q=edge",
 "http.response.status_code":200,"sensepitch.request.outcome":"completed",
 "sensepitch.duration.total_ns":5321000,"http.response.body.size":5120,
 "client.address":"192.0.2.7","user_agent.original":"Mozilla/5.0 ...", ...,
 "event.name":"sensepitch.request","trace_id":"4bf92f3577b34da6a3ce929d0e0e4736",
 "span_id":"00f067aa0ba902b7"}
````

`requestLog.plainText: true` switches standard out to the legacy single line format, useful for
local debugging.

`requestLog.disabled: true` switches the request log off, the metrics per status code stay.
`disabled: true` on a destination skips only that one, e.g. standard out while the OTLP export
stays. Both are flags rather than an empty list, so a later configuration layer, e.g. an
environment variable like `SENSEPITCH_EDGE_REQUEST_LOG_DISABLED=true`, can switch off a default.

### Destinations

With `requestLog.destinations` the request log is written to several destinations, each with its
own settings. `stdout` writes JSON lines (or plain text) to standard out, `otlp` sends the records
via OTLP/HTTP with protobuf encoding, e.g. to VictoriaLogs or an OpenTelemetry collector:

````yaml
requestLog:
  destinations:
    - type: stdout
    - type: otlp
      name: victorialogs          # metric label, defaults to the type
      anonymizeClientIp: true
      otlp:                       # settings of the OTLP destination, mandatory for type otlp
        endpoint: http://victorialogs:9428/insert/opentelemetry/v1/logs
        headers:
          VL-Stream-Fields: service.name,server.address
        secretHeaders:            # headers with secret values, see Secrets
          - name: Authorization
            secret:
              file: /etc/sensepitch-edge/secrets/victorialogs-auth
        resourceAttributes:       # defaults: service.name sensepitch-edge,
                                  # service.instance.id host name, service.version
          deployment.environment: prod
        timeoutMillis: 10000      # defaults shown
        initialRetryDelayMillis: 1000
        maxRetryDelayMillis: 30000
        flushIntervalMillis: 1000
        batchBytes: 1048576       # per event loop buffer and request
        maxBufferedBytes: 67108864  # default and minimum 2 × event loops × batchBytes
        maxConcurrentRequests: 32 # defaults to the number of event loops
        maximumUnsentLogAgeMillis: 300000
        compression: gzip         # or none
        compressionLevel: 1       # 1 fastest (default) .. 9 smallest
````

`type`, `name` and `anonymizeClientIp` apply to every destination, `plainText` to `stdout` only.
The `name` defaults to the type, but several `otlp` destinations must be named: the name
identifies a destination across a reload (see Configuration reload), and a positional default
would shift when a destination is inserted. Renaming a destination counts as removing it and
adding a new one.
Everything specific to OTLP is in the `otlp` object, which is rejected on a `stdout` destination.

- **`anonymizeClientIp`:** per destination. The client address is truncated to its network, `/24`
  for IPv4 (`192.0.2.7` becomes `192.0.2.0`) and `/48` for IPv6, and the client port is left out.
  The country and ASN are still derived from the full address.
- **Header samples:** `sensepitch.request.sample_headers` is configured once for all
  destinations, see `fingerprint.sampleHeadersInterval` in [Fingerprinting](#fingerprinting).
- **Batching:** each event loop encodes its records into a buffer of its own, so logging a request
  allocates nothing and needs no shared queue. A buffer is handed to the sender when it reaches
  `otlp.batchBytes` or after `otlp.flushIntervalMillis`, and the event loop continues with an
  empty one from a pool. One request carries one batch.
- **Outages:** connection errors, timeouts and the status codes 429, 502, 503 and 504 are retried
  with exponential backoff, honouring `Retry-After`. The nominal delay starts at
  `otlp.initialRetryDelayMillis` (1000 ms) and doubles up to `otlp.maxRetryDelayMillis`
  (30000 ms). Jitter picks between half and all of that delay. Omitted values use these
  defaults. Zero or negative values or a maximum below the initial delay reject the
  destination. A maximum above `otlp.maximumUnsentLogAgeMillis` lets batches age
  out between two probes. A longer `Retry-After` can exceed the configured maximum, capped
  at 300 seconds. Changing either option on reload replaces the destination: new records use
  the new delays, buffered records drain with the old settings. The batches wait meanwhile,
  so a restart of the log server loses no records. The waiting batches are limited by
  `otlp.maxBufferedBytes`; when the limit is reached, new records are dropped and counted in
  `sensepitch_request_log_dropped_total`, the waiting ones are kept. After the outage the extra
  buffers are released again. Other errors, e.g. status 400, cannot succeed by retrying, the batch
  is dropped and counted in `sensepitch_request_log_export_failed_total`.
- **Compression:** posts are compressed with gzip and sent with `Content-Encoding: gzip`, which
  VictoriaLogs and the OpenTelemetry collector accept. The records repeat hosts, attribute keys
  and user agents, so a post shrinks several times. Each destination compresses on one dedicated,
  bounded thread, never on an event loop; the thread is shut down when the destination stops.
  `otlp.compressionLevel` ranges from `1` (fastest, the default) to `9` (smallest); a higher level
  trades CPU for fewer bytes on the wire. The measured trade-off is in
  [the request log design](doc/design/request-log.md#gzip-on-one-dedicated-compression-thread).
  Set `otlp.compression: none` for a log server without gzip support; it would reject the posts
  with a 4xx status, counted in `export_failed_total`.
- **Memory:** about `otlp.batchBytes` per event loop, plus the waiting batches up to
  `otlp.maxBufferedBytes`. Buffers are kept in memory only: when the proxy itself is restarted
  during an outage of the log server, the waiting records are lost. At shutdown the proxy tries
  to send them within the drain timeout, see Shutdown.
- **VictoriaLogs:** the `VL-Stream-Fields` header selects the
  [log stream](https://docs.victoriametrics.com/victorialogs/keyconcepts/#stream-fields) fields.
  Keep them to a few low-cardinality fields, never `client.address` or `url.path`.
- **Environment variables:** destinations are indexed, map entries have a key and a value
  variable:

  ````
  SENSEPITCH_EDGE_REQUEST_LOG_DESTINATIONS_0_TYPE=otlp
  SENSEPITCH_EDGE_REQUEST_LOG_DESTINATIONS_0_OTLP_ENDPOINT=http://victorialogs:9428/insert/opentelemetry/v1/logs
  SENSEPITCH_EDGE_REQUEST_LOG_DESTINATIONS_0_OTLP_HEADERS_0_KEY=VL-Stream-Fields
  SENSEPITCH_EDGE_REQUEST_LOG_DESTINATIONS_0_OTLP_HEADERS_0_VALUE=service.name
  SENSEPITCH_EDGE_REQUEST_LOG_DESTINATIONS_0_OTLP_SECRET_HEADERS_0_NAME=Authorization
  SENSEPITCH_EDGE_REQUEST_LOG_DESTINATIONS_0_OTLP_SECRET_HEADERS_0_SECRET_FILE=/etc/...
  ````

- **Credentials:** put them into `otlp.secretHeaders`, not `otlp.headers`. The configuration,
  including `otlp.headers`, is logged at startup and in the diff of a reload; a secret header
  shows only its file, or a masked inline value. A header must not be in both. A changed secret
  file replaces the destination on the next reload, the old one drains its buffered records with
  the old header.

### Trace context

OpenTelemetry has no request id attribute; requests are identified by their trace context. The
edge assigns every request a W3C trace context: the `span_id` is the request id, logged with the
`trace_id` and sent to upstream in the `traceparent` header. Backends that read the header, which
OpenTelemetry instrumented ones do, continue the trace, so their logs and traces correlate with
the edge.

The edge faces the internet, so by default it ignores a `traceparent` sent by the client, starts
a new trace and removes `tracestate`. The client's header is logged as
`http.request.header.traceparent`. When a trusted CDN or load balancer in front of the edge sets
the header, continue its trace:

````yaml
traceContext:
  trustTraceparent: true
````

A trace started by the edge is flagged as sampled, so backends with a parent based sampler record
it.

### Fields

In the code, the OpenTelemetry names are defined in `OtelLogFields`, the Sensepitch extensions in
`SensepitchLogFields`.

Record level fields are top level keys in JSON and the fields of the log data model in OTLP:

| JSON key | OTLP | Content |
|---|---|---|
| `timestamp` | `time_unix_nano` | start of the request |
| — | `observed_time_unix_nano` | when the record was produced, after the response was sent |
| `event.name` | `event_name` | `sensepitch.request`, identifies request log records |
| — | `severity_text`, `severity_number` | `INFO` (9), `WARN` (13) for server errors and failed requests |
| `trace_id`, `span_id` | same, plus `flags` | trace context of the request, the span id is the request id |
| — | `body` | summary, e.g. `GET /search?q=edge 200` |

Attributes, semantic convention names:

| Name | Content |
|---|---|
| `client.address`, `client.port` | client, subject to `anonymizeClientIp` |
| `server.address`, `server.port` | requested host (sanitized `Host` header) and local port |
| `http.request.method` | method, `_OTHER` for unknown methods, then `http.request.method_original` holds it |
| `url.scheme`, `url.path`, `url.query` | `https` with TLS; the request target split at `?`. For a challenge answer, the query holds the browser's telemetry, including its timezone and `navigator.webdriver`, see the [challenge test README](src/test/javascript/README.md) and [browser fingerprinting](doc/design/browser-fingerprinting.md) |
| `http.route` | the matched route: the path pattern of a path route, e.g. `/api/*`, else the `uri` pattern of the site, `/*` if it has none. Absent if no site matched |
| `network.protocol.name`, `network.protocol.version`, `network.transport` | `http`, `1.1`, `tcp`; over [HTTP/3](#http3-over-quic) `http`, `3`, `quic` |
| `tls.protocol.name`, `tls.protocol.version`, `tls.cipher` | e.g. `tls`, `1.3`, `TLS_AES_128_GCM_SHA256` |
| `http.response.status_code` | status code |
| `http.response.header.content-type` | response content type, string array |
| `http.request.body.size`, `http.response.body.size` | body bytes |
| `http.request.size`, `http.response.size` | bytes including headers |
| `user_agent.original` | `User-Agent` header |
| `http.request.header.<name>` | string arrays, for `accept-language`, `sec-ch-ua`, `sec-ch-ua-platform`, `sec-ch-ua-mobile`, `referer`, `signature-agent` and the client's `traceparent` |
| `geo.country.iso_code` | country of the client address, if the IP lookup knows it |
| `error.type` | exception class, or the status code for a server error without exception |
| `exception.type`, `exception.message` | the exception, if the request failed |

Attributes without a semantic convention:

| Name | Content |
|---|---|
| `sensepitch.connection.id`, `sensepitch.connection.request_count` | groups the requests of a keep-alive connection, over HTTP/3 those of a QUIC connection |
| `sensepitch.request.outcome` | how the request ended for the client, always present, see below |
| `sensepitch.response.source` | who produced the response: `upstream`, `static`, `fallback` or `edge`; absent if no response was written, see Request outcome |
| `sensepitch.upstream.status` | status of the upstream response when the edge replaced it with a fallback page |
| `sensepitch.config.id` | First 16 hex characters of SHA-256 over the masked configuration YAML active when the request started. Nodes running the same edge version with identical masked YAML log the same id. Secret file paths are part of the YAML. |
| `sensepitch.protection.outcome` | deflector outcome: `passed`, `bypassed`, `method_rejected`, `challenge_sent`, `answer_accepted`, `answer_rejected`, the label values of `sensepitch_deflector_requests_total` |
| `sensepitch.upstream.name`, `sensepitch.upstream.target` | the upstream that served the request: its name in the configuration, e.g. `upstreams.backend` or `sites.example.com.paths./api/*.upstream`, and its configured `host:port`. A static response has its path as name, e.g. `sites.example.com.response`, and no target. Absent when the edge answered itself, e.g. with a challenge |
| `sensepitch.client.asn` | autonomous system number of the client address |
| `sensepitch.crawler.vendor`, `sensepitch.crawler.list`, `sensepitch.crawler.tier`, `sensepitch.crawler.types`, `sensepitch.crawler.match` | the [known crawler](#crawler-ip-lists) of the request, the most relevant list of the client address or a `User-Agent` entry, and how it matched, see the `Sp-Crawler-*` headers; the tier is a number, the types a string array. Before, `sensepitch.ip_traits` held them with the country and ASN in one string |
| `sensepitch.tls.client.ja4` | JA4 TLS fingerprint, if enabled |
| `sensepitch.request.fingerprint.sp1` | fingerprint of the request headers, version 1, if enabled, see [Fingerprinting](#fingerprinting) |
| `sensepitch.protection.admission_token` | admission token of the protection: of a valid admission cookie, or the token issued for an accepted challenge answer |
| `sensepitch.protection.admission_original_token`, `sensepitch.protection.admission_revisits` | the original admission token and number of expired admissions from verified `admission0` history, or the values issued with the response. Present in JSON and OTLP logs when history is available |
| `sensepitch.protection.challenge_delay_ms` | on the request of the challenge page's stylesheet or script: milliseconds from issuing the challenge in the browser's `sensepitch-ch` cookie to receiving the request, about one round trip for the stylesheet, plus the parse time of the page for the script. Negative if another node with a clock ahead issued the challenge. Absent without a valid challenge cookie, see `sensepitch_challenge_delay_seconds` |
| `sensepitch.traffic.type` | `human`, `bot` or `unknown`, see the `Sp-Traffic-Type` header |
| `sensepitch.protection.bypass` | reason the protection was bypassed: `config-ip-match`, `config-uri-match` (a configured `bypass.remotes`, `bypass.uris` or `bypass.uriRegexps`), `crawler-agent-match`, `crawler-prefix-agent-match`, `crawler-fragment-agent-match`, `crawler-regexp-agent-match` (an admitted `User-Agent` entry, matched exactly, by prefix, fragment or regexp), `crawler-ip-match` (admitted IP list with a User-Agent, including a listed agent) |
| `sensepitch.request.cookie_present` | whether a cookie header was sent, not its content |
| `sensepitch.request.header_names` | names of the request headers in the order and spelling the client sent them, without the headers the edge added or changed. Before, `host` came last in lower case and the edge's headers were listed |
| `sensepitch.duration.receive_ns`, `…response_ns`, `…total_ns` | durations, see `RequestLogInfo` |

The OTLP export also identifies the edge: the resource has `service.instance.id`, the
`HOSTNAME` environment variable (the pod name in Kubernetes) or else the host name, and
`service.version`, the edge version. `otlp.resourceAttributes` overrides both.

### Request outcome

`sensepitch.request.outcome` tells how the request ended for the client: completed, or why not.
Who produced the response is `sensepitch.response.source`: `upstream`, `static` (a configured
response), `fallback` (a fallback page replaced the upstream's `500`/`503`) or `edge` (a challenge,
a redirect or rejection, an error response). The outcome values are few, so they suit dashboards
to see at a glance whether the edge, the upstream or the client is involved. The metric
`sensepitch_ingress_request_outcomes_total` counts the same values:

| Value | Meaning |
|---|---|
| `completed` | the response was sent completely, whoever produced it, see `sensepitch.response.source` |
| `upstream_connect_failed` | the connection to the upstream failed (502) |
| `upstream_connection_limit` | the upstream had `connectionPool.maxConnections` connections open (503) |
| `upstream_write_failed` | forwarding the request to the upstream failed (502) |
| `upstream_closed` | the upstream closed the connection before its response was complete (502, or the client connection is closed if the response had started). Before, the request waited for `upstream_timeout` |
| `upstream_timeout` | the upstream did not respond within the response timeout (504) |
| `request_timeout` | the client did not complete the request in time (408) |
| `request_too_large` | the request header (431) or request line (414) is larger than the edge accepts, `listen.connection.maxHeaderSize` (default 8192 bytes) and `maxInitialLineLength` (default 4096), or the body is larger than `maxRequestBodyBytes` (413, or a close once the response started; default no limit) |
| `response_write_timeout` | the client did not take the response in time |
| `client_aborted` | the connection closed before the response was complete (499); the upstream connection is closed at once. Before, the rest of the response was read from the upstream and the connection stayed open until the upstream closed it |
| `edge_error` | another error, answered with 502 |

### Migrating from the previous JSON format

The JSON keys were renamed. Collectors that recognised the records by `type: request` must filter
on `event.name: sensepitch.request` instead:

| Previous | Now |
|---|---|
| `type` | `event.name` |
| `time` | `timestamp` |
| `request_id` | `span_id`; the connection is `sensepitch.connection.id` and `…request_count` |
| `host`, `remote_addr` | `server.address`, `client.address` |
| `method`, `uri`, `protocol`, `status` | `http.request.method`, `url.path` + `url.query`, `network.protocol.*`, `http.response.status_code` |
| `content_bytes`, `bytes_received`, `bytes_sent` | `http.response.body.size`, `http.request.size`, `http.response.size` |
| `receive_nanos`, `response_nanos`, `total_nanos` | `sensepitch.duration.*_ns` |
| `headers.*` | `http.request.header.*`, string arrays |
| `user_agent`, `referer`, `signature_agent` | `user_agent.original`, `http.request.header.referer`, `http.request.header.signature-agent` |
| `cookie`, `header_names`, `admission_token`, `bypass` | `sensepitch.request.cookie_present`, `sensepitch.request.header_names`, `sensepitch.protection.admission_token`, `sensepitch.protection.bypass` |
| `ip_traits` | `geo.country.iso_code`, `sensepitch.client.asn`, `sensepitch.crawler.*` |
| `error` | `error.type`, `exception.type`, `exception.message` |

Upstreams now receive the edge's `traceparent` header on every request, see Trace context.

Later, `sensepitch.admission_token` and `sensepitch.bypass` moved next to
`sensepitch.protection.outcome`: they are now `sensepitch.protection.admission_token` and
`sensepitch.protection.bypass`.

## Diagnostic logging

Diagnostic messages go to standard error at level `INFO`, the request log goes to standard out.
To trace the proxy, select the trace configuration that is part of the JAR with Log4j2's own
environment variable, or point it to an own file:

````
LOG4J_CONFIGURATION_FILE=classpath:log4j2-trace.xml
````

An own configuration file needs `shutdownHook="disable"` on its `<Configuration>` element, like
the bundled ones: otherwise Log4j2 stops in parallel to the graceful shutdown on `SIGTERM`, and the
shutdown messages are lost. The proxy stops Log4j2 itself when the shutdown is complete.

Tracing costs a level check per trace call. For maximum performance,
`SENSEPITCH_EDGE_DISABLE_TRACE=true` (or `yes`, `on`, like a configuration flag) removes the
trace code completely, a configured trace level then has no effect. The former variable `SENSEPITCH_EDGE_LOG_LEVEL` is no longer supported.

## Network transport

On Linux x86_64 and aarch64 the edge uses Netty's native epoll transport, elsewhere the JDK's NIO;
the startup log names it (`transport: epoll`). With epoll, HTTP/3 sends several datagrams of a
connection in one system call (GSO) and receives coalesced datagrams (GRO).
`-Dio.netty.transport.noNative=true` forces NIO, e.g. to rule out the native transport when
investigating a problem. See [transport.md](doc/design/transport.md).

## Build verification

The integration tests run with `./mvnw verify` and require Node.js 22 or newer on `PATH` for
the challenge JavaScript suite. See [its test README](src/test/javascript/README.md).

## Container image

Build and run the image with Docker (or a compatible builder such as Podman). The image packages
the shaded JAR from `target/`, so build that first:

````
./mvnw clean package
docker build -t ghcr.io/sensepitch/sensepitch-edge .
docker run --rm -p 17443:17443 \
  -v $PWD/config.yml:/etc/sensepitch/config/config.yml:ro \
  ghcr.io/sensepitch/sensepitch-edge
````

The image runs the shaded JAR on a Temurin 25 JRE as a non-root user, with `java` as PID 1 so
`SIGTERM` reaches the graceful shutdown. Files the configuration references (TLS keys and
certificate, an IPinfo database that is not downloaded into a scratch directory) must be
mounted as well. The base-image and registry choices
are in [doc/design/oci-image.md](doc/design/oci-image.md). The
`image` job of the [CI workflow](.github/workflows/ci.yml) builds and pushes it on pushes to `main`
and `v*` tags, from the JAR the CI build verified. Images are tagged with the version of the JAR inside, e.g.
`0.1-20261112.153045-dbe0c1a`; `main` follows the newest build of `main`, `latest` the newest
release.

The image is smoke-tested by `OciImageIT`, one of the tests the nightly build adds with
`-Dexcessive`: the profile builds the image `sensepitch-edge:oci-smoke` from the JAR of the same
build and checks that the container starts, serves HTTPS and stops on `SIGTERM`.

```bash
./mvnw clean verify -Dexcessive
```

It requires Docker access, Bash, and curl. The standard Maven gate skips this test and needs no
Docker. Changed on 2026-12-01: the `oci-image` profile (`-Poci-image`, which tested an image built
beforehand) is removed; `-Dexcessive` builds the image itself.

## Plain HTTP redirect

`listen.httpPort` (default `0`, off) opens a plain HTTP listener that answers every request for a
served host with a `308` redirect to the same URL on HTTPS, see
[encrypted transport](doc/design/encrypted-transport.md). The redirect uses
`listen.redirectHttpsPort`, or `listen.httpsPort` when that is `0` (the default); port `443` is
left out of the URL. Set `redirectHttpsPort` when clients reach the HTTPS listener on another
port than it binds, e.g. a Kubernetes Service or `hostPort` 443 in front of container port 17443,
or the `iptables` redirect under [Local testing](#local-testing):

```yaml
listen:
  httpsPort: 17443
  httpPort: 17080
  redirectHttpsPort: 443
```

Before 2026-11-29 the redirect always used `listen.httpsPort`; such a setup redirected to
`https://<host>:17443/...`.

## HTTP/3 over QUIC

`listen.quic.enable: true` binds a UDP listener for HTTP/3 next to the TLS listener and announces
it with `Alt-Svc: h3=":<advertisedPort>"; ma=86400` on every response of the TLS listener;
browsers try HTTP/3 only after such an announcement, or an HTTPS DNS record with `alpn=h3`. Off
by default. The requests pass the same pipeline as over TCP, with the same certificates, routing,
protection, request log and timeouts; the upstream gets HTTP/1.1 as before. Design and decisions:
[quic-http3.md](doc/design/quic-http3.md).

```yaml
listen:
  httpsPort: 17443
  quic:
    enable: true
    # the UDP port the clients reach, e.g. a Kubernetes hostPort 443 in front of 17443
    advertisedPort: 443
```

| Key | Default | Meaning |
|---|---|---|
| `enable` | `false` | binds the UDP listener and sends `Alt-Svc` |
| `port` | `listen.httpsPort` | the UDP port bound on `listen.address` |
| `advertisedPort` | `port` | the port in `Alt-Svc` |
| `maxConcurrentStreams` | 128 | requests a client may have open on one connection |
| `maxPendingHandshakes` | 1000 | handshakes not complete yet, a new connection above it is closed |
| `handshakeTimeoutSeconds` | 10 | a handshake not complete by then is closed |

All keys need a restart. The idle timeout of a QUIC connection is
`listen.connection.receiveTimeoutSeconds`, the wait for the next request on a keep-alive TCP
connection. The firewall must let UDP to the port through; when it drops UDP, browsers fall back
to TCP. The native QUIC library ships for Linux x86_64 and aarch64 only, a start with QUIC enabled
fails on other platforms. The metrics:
[`sensepitch_quic_handshakes_*`](#sensepitch_quic_handshakes_totaloutcome-and-sensepitch_quic_handshakes_pending).

## Redirect of a bare host to `www.`

A host listed in `listen.hosts` but served by no site, e.g. `example.org` next to the site
`www.example.org`, is redirected to the `www.` host, keeping the path and the query:
`https://example.org/products/42?utm=x` gets `https://www.example.org/products/42?utm=x`. `GET`
and `HEAD` get `301`, other methods `308`, so a `POST` is repeated with its body. The target host
is always the configured `www.` host, never one from the request. Any other host the edge does not
serve gets a `307` to `unservicedHost.defaultLocation`, with every path but `/` sent to
`/NOT_FOUND`. See [www-redirect-draft.md](doc/design/www-redirect-draft.md).

Fixed on 2026-11-30: before, every path but `/` of the bare host, also `/` with a query, was
redirected to `https://www.<host>/NOT_FOUND`, and every method got `301`. Nothing to migrate.

## Kubernetes

The standalone Helm chart deploys the edge with health probes, a ConfigMap, mounted Secrets,
and optional Prometheus scraping. See the [chart operator guide](charts/sensepitch-edge/README.md).

## Local testing

````
iptables -t nat -A OUTPUT -o lo -p tcp --dport 80  -j REDIRECT --to-port 7080
iptables -t nat -A OUTPUT -o lo -p tcp --dport 443 -j REDIRECT --to-port 7443
````

## Blogs about high performance Edge Proxy

- https://dropbox.tech/infrastructure/how-we-migrated-dropbox-from-nginx-to-envoy
- https://blog.cloudflare.com/pingora-open-source/
