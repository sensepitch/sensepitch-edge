# Slow client protection (draft)

**Draft, decided, implemented.** This is the research for the `TODO.md` entry "Slow clients
and large requests" under "Ingress, HTTP": a better protection than one per request timeout, which
gives legitimate uploads more time and simple `GET` requests, which should arrive in one go, a
stricter limit, and a client that reads the response slowly a bound as well (entry 8, added
2026-11-29 when the draft was renamed from "slow request protection"). The maintainer ticked the
choices in `TODO.md`; "Design decisions" records them with `[x]`, and "Implementation plan" splits
them into ordered entries, whose remaining open values are marked `[ ]`; the maintainer chose them
on 2026-11-30 (entries 1, 3, 7 and 8). On 2026-11-29 the maintainer simplified the plan: no
`requestHeadTimeoutSeconds`, one tight timeout for the next request head is enough, and one timer
per connection, due at the nearest event, to keep the overhead low; "A. Timeout for the next request
head" was revised for it. The former entry 4, a tight timeout for the next head, was dropped the
same day: the head stays on `receiveTimeoutSeconds`. The same day A was reopened after measuring
what a waiting connection costs, and settled again on one value. It covers the receive timeouts in
[`IngressTimeoutHandler`](../../src/main/java/org/sensepitch/edge/IngressTimeoutHandler.java) with
its [`ConnectionConfig`](../../src/main/java/org/sensepitch/edge/ConnectionConfig.java), the decoder
refusals in
[`DecoderFailureHandler`](../../src/main/java/org/sensepitch/edge/DecoderFailureHandler.java) and
the pipeline set up in [`Proxy`](../../src/main/java/org/sensepitch/edge/Proxy.java) (`start()` and
`addHttpHandlers`). It continues the "Slow uploads" part of
[request-body-limit-draft.md](request-body-limit-draft.md), which added the total body timeout
`receiveBodyTimeoutSeconds`. Once the choices are made, the result goes into a design document for
the receive and send timeouts and this draft is removed.

The code facts were read on `main` at `735309f` on 2026-11-26, with Netty 4.2.21.Final (the
version in `pom.xml`), and checked again for the implementation plan on `main` at `9752df1` on
2026-11-28 and for the simplification on `main` at `ec37845` on 2026-11-29.

## What to implement

A summary of "Implementation plan"; the reasons are in "Design decisions" and in the entries.

| # | What it adds | Status | Still open |
| --- | --- | --- | --- |
| 1 | a receive timeout on the plain HTTP listener, counted with `ingress="plain_http"` | done 2026-11-29, label 2026-11-30 | nothing |
| 2 | `maxInitialLineLength` and `maxHeaderSize` configurable | done 2026-11-28 | nothing |
| 3 | `receiveBodyTimeoutSeconds` on by default, 300 s | done 2026-11-30 | nothing |
| 4 | the counter `sensepitch_ingress_timeout` with `receive_*` and `send_*` phases, `receive_body_idle` apart from the head | done 2026-11-29 | nothing |
| 5 | a minimum receive body rate, 500 bytes/s after 20 s, phase `receive_body_rate` | done 2026-11-29 | nothing |
| 6 | an optional `maxRequestBodyBytes` | done 2026-11-29 | nothing |
| 7 | refuse a body in `GET`, `HEAD` and `DELETE` with 400 | done 2026-11-30 | nothing |
| 8 | a bound for a slow read: the idle send timeout counts the bytes taken from the outbound buffer as progress | done 2026-11-30 | nothing |

Not covered: the number of connections one client address holds. Each entry bounds how long a
connection is held, not how many there are, see "Planned improvements".

## Purpose and scope

A slow client holds a connection, and once its request head is complete also an upstream
connection, for as long as the edge waits for it. The attacks are known as Slowloris (the head is
sent slowly), slow POST (the body is sent slowly) and slow read (the response is read slowly).
The OWASP Denial of Service Cheat Sheet
(read on 2026-11-26, no version or date on the page) describes them: "Slow HTTP attacks deliver
HTTP requests very slow and fragmented, one at a time", so that "the server will keep resources
stalled while waiting for the missing incoming data".

These rules bound the design:

- The proxy is transparent: it forwards what the client sends and the upstream decides. A limit
  that a legitimate client can hit is a caveat for operators.
- Every timer and counter is bounded and runs on the connection's event loop, never blocking it
  (`AGENTS.md`).
- One timer per connection (maintainer, 2026-11-29): at most one scheduled task, due at the
  nearest event; further deadlines of the same phase (the total, a rate) cap it instead of
  scheduling their own task, and a received part does not reschedule it.
- Keep the semantics and defaults of the existing configuration unless a choice changes them, and
  report each such change.
- Metric labels have a bounded set of values; a refused request is counted in
  `sensepitch_ingress_timeout` (labels `ingress`, `phase`) and reported with the outcome
  `request_timeout` in the request log and `sensepitch_ingress_request_outcomes_total`.

## Overview: what bounds a request today

### One timer serves several phases

`IngressTimeoutHandler` keeps one current timer (`task`) with at most one scheduled task. For a
request with a body that timer is capped by the fixed deadline of `receiveBodyTimeoutSeconds`;
until 2026-11-29 the cap was a second scheduled task (`requestDeadline`). When the idle timeout and
the cap are due at once, only the idle timeout's phase is counted; the two tasks counted both. The
phases, in the order of a connection:

| Phase | Timer | Moved by | Answer, `phase` label |
| --- | --- | --- | --- |
| TLS handshake | `SniHandler` and `SslHandler`, 10 s each (Netty default) and `receiveTimeoutSeconds` from accept | nothing | close; 408 and `receive_head` if the receive timeout fires first |
| head of the first request | `receiveTimeoutSeconds` from accept | nothing, see below | 408, `receive_head` |
| body | `receiveTimeoutSeconds`, idle | every `HttpContent` | 408, `receive_body_idle` |
| body, total | `receiveBodyTimeoutSeconds` from the complete head, `0` = off (default), caps the body timer | nothing | 408, `receive_body_total` |
| wait for the response | `httpResponseTimeoutSeconds` from the end of the HTTP request | nothing | 504, outcome `upstream_timeout` |
| writing the response | `sendTimeoutSeconds`, idle | every completed write; since entry 8 also bytes taken from the outbound buffer | close, outcome `response_write_timeout` |
| rest of the body after an early response | `receiveTimeoutSeconds`, idle; since 2026-11-30 the staged close, 2 s idle, 10 s total, 2 MiB, see [lingering-close-draft.md](lingering-close-draft.md) | every `HttpContent`; since 2026-11-30 every read | close, `receive_after_send`; since 2026-11-30 `linger` |
| keep-alive wait and head of the next request | `receiveTimeoutSeconds` from the end of the response | nothing, see below | 408, `keep_alive` |

Defaults in `ConnectionConfig.DEFAULT`: read 30 s, write 30 s, response 15 s, request 0 (off).

Details, read from the code:

- The handler is added in the channel initializer, after `SniHandler` and before TLS is
  established, so `handlerAdded` creates the `receive_head` timer at accept, not after the TLS
  handshake as the `ConnectionConfig` doc says. The handshake time counts into the read timeout.
- `SniHandler(Mapping)` uses `AbstractSniHandler.DEFAULT_HANDSHAKE_TIMEOUT_MILLIS` (10 s) to wait
  for the ClientHello and passes the same value to the `SslHandler` it creates
  (`newSslHandler` calls `setHandshakeTimeoutMillis`). Read with `javap -c` from
  `netty-handler-4.2.21.Final.jar`; not configured by the edge.
- The handler sits after `HttpServerCodec`, so it sees decoded messages only. The decoder emits
  the `HttpRequest` when the head is complete. Until then no message reaches the handler and the
  timer is not moved: **the head is already bounded by a total of `receiveTimeoutSeconds`**, from
  accept for the first request and from the end of the previous response on a keep-alive
  connection. The head size is bounded by the decoder limits, 4096 bytes request line and 8192
  bytes header, answered with 414 and 431 by `DecoderFailureHandler`.
- `hasBody` decides from the head: chunked, or `Content-Length` above 0. Only then the cap of
  `receiveBodyTimeoutSeconds` is set and the keep-alive decision waits for the end of the body.
- A received part only records its time (`touch`); the scheduled task, when it runs before the
  nearest deadline, schedules itself for the rest. So a body of many parts costs no scheduling
  per part, and the cap moves the scheduled task only when it is nearer than the idle deadline.
- For a request without a body the codec emits the empty `LastHttpContent` right after the head,
  so the response timeout starts at once; there is no receive phase left after the head.
- Every `HttpContent`, however small, calls `task.touch()`. A body sent at one byte per 29 s stays
  open as long as `receiveBodyTimeoutSeconds` is off.
- The `Keep-Alive: timeout=` header of a response advertises `receiveTimeoutSeconds`.

### Experiment (measured)

Measured on 2026-11-26 on `735309f` in the turn's sandbox (2 cores), with a throw-away JUnit test
(not committed): an `EmbeddedChannel` with a mock ticker, `HttpServerCodec`, `IngressTimeoutHandler`
(`receiveTimeoutSeconds` 10, `receiveBodyTimeoutSeconds` 0) and a handler that records the
messages.

- A 36-byte `GET` head sent one byte per simulated second: no message reached the handler, and
  the connection was closed after 10 s with `first_request` counted once. The trickled head did
  not move the timer.
- `GET / HTTP/1.1` with `Host` only: `DefaultHttpRequest`, then the empty last content, in one
  read.
- `GET` with `Content-Length: 3`: the head first, then one `DefaultHttpContent` per one-byte
  read, then `DefaultLastHttpContent`. Netty reads the body of a `GET` like any other.
- `GET` with `Transfer-Encoding: chunked`: the head first, the empty last content only after
  `0\r\n\r\n`.

### How a request head arrives (inferred, not measured)

From general protocol knowledge and the RFCs named, discussed on 2026-11-29; not measured with
the edge or on real traffic.

- Size: about 300-800 bytes without cookies, 1-4 KB with cookies, up to about 8 KB on sites with
  many cookies; bots and API clients often send under 200 bytes. Cookies and long `Referer` URLs
  make up most of the size. The decoder limit of 8192 bytes (entry 2) is above nearly all of
  them.
- One burst: a client writes the head in one write. A TCP segment carries about 1448-1460 bytes
  on a 1500-byte MTU, less on PPPoE, VPN or IPv6 minimum-MTU paths. The initial congestion
  window of 10 segments (RFC 6928, about 14 KB) sends a larger head back to back without waiting
  for an ACK, so it arrives within about one round trip.
- One read under TLS: a browser puts the request into one TLS record (up to 16 KB of plaintext).
  `SslHandler` decrypts only complete records, so the codec gets the head in one read, however
  many segments carried it. Only TLS traffic enters the request pipeline.
- A lost segment can still spread a legitimate head out in time: the retransmission waits for the
  retransmission timeout, 1 s initially (RFC 6298), at least 200 ms on Linux, longer on poor
  mobile links. A tight head timeout is therefore a few seconds, not a few round trips.

### Resources of a waiting connection (measured)

Measured on 2026-11-29 with the fat JAR built from `b81c2cf` plus that day's uncommitted
changes. Versions: Netty 4.2.21.Final, netty-tcnative-boringssl-static 2.0.85.Final, OpenJDK 25.0.5
with default flags. Machine: Linux 7.0.0, AMD Ryzen AI 7 PRO 360 (16 threads), 61 GiB. The proxy
served a static site with `receiveTimeoutSeconds: 3600`, a fresh process per state. A Python client
(OpenSSL 3.0.13, TLS 1.3) on the same host held 5000 connections in one state. The script was
thrown away, not committed.

Per connection: the growth of the proxy's RSS, and of the used heap after `jcmd GC.run`, each
over the value before the connections. Kernel socket memory (`ss -tm`) was 0 in every state,
because the edge reads whatever arrives. Two runs: the heap agreed within 2 %, the RSS within
about 10 % (17 % for TCP only). The table shows the range.

| State | RSS per connection | Heap per connection |
| --- | --- | --- |
| TCP accepted, no ClientHello | 7.7-9.0 KB | 3.8 KB |
| TLS 1.3 established, idle | 22-24 KB | 5.2-5.3 KB |
| TLS established, a 16 KiB record sent without its last byte | 51-54 KB | 5.3 KB |
| TLS established, a 7.7 KB head of 77 lines in 1-byte records, without the final CRLF | 37-41 KB | 22.6-22.7 KB |

- The pipeline order is `SniHandler` (which replaces itself with `SslHandler`),
  `TlsSessionHandler`, `CountByteIoHandler`, `HttpServerCodec` (the channel initializer in
  `Proxy`). `CountByteIoHandler` counts decrypted bytes. A partial TLS record waits in the
  `SslHandler` cumulation and is counted nowhere.
- A partial TLS record costs about 30 KB more than an idle connection. A client can bring the
  connection into that state while the edge waits for the next head, without sending a byte of
  a request. A partial head costs about 15 KB more, mostly heap for the parsed header lines.
  Inferred: a head of fewer, longer lines costs less heap.
- So the costliest waiting state is reached before the codec sees anything.

### Attack vectors and what bounds them

Each attack opens many connections and holds each one as long as the edge allows, at the cost
that the connection's state allows. The cost per connection is from "Resources of a waiting
connection". "Today" is read from the code. The planned bound refers to the entries of
"Implementation plan".

| Vector | Holds | Cost per connection | Today | Planned |
| --- | --- | --- | --- | --- |
| Connection flood: TCP accepted, no ClientHello | a socket | 8-9 KB | `SniHandler` 10 s, and `receiveTimeoutSeconds` from accept | unchanged |
| Slow TLS handshake: the ClientHello or the handshake trickled | a socket, the TLS state | up to the idle value (not measured) | `SniHandler` and `SslHandler` 10 s each | unchanged |
| Idle after the handshake, or an idle keep-alive connection | a socket, the TLS state | 22-24 KB | `receiveTimeoutSeconds` (30 s) | A: stays `receiveTimeoutSeconds` |
| Partial TLS record: one record sent without its last byte | a socket, the TLS state, the record | 51-54 KB | `receiveTimeoutSeconds` (30 s) | A: stays `receiveTimeoutSeconds` |
| **Slowloris**: the head trickled, e.g. one header line at a time | a socket, the TLS state, the partial head | 37-41 KB | `receiveTimeoutSeconds` from accept or from the previous response, total | A: stays `receiveTimeoutSeconds` |
| Slowloris on the plain HTTP listener | a socket, the partial head | not measured | `receiveTimeoutSeconds` from accept, total (entry 1, done) | unchanged |
| Slow POST (R.U.D.Y.): a body announced and trickled | in addition an upstream connection | not measured | `receiveTimeoutSeconds` idle; `receiveBodyTimeoutSeconds` off | entries 3 and 5 |
| Oversized head | the decoder buffer | up to the limits | 414 and 431 at 4096 and 8192 bytes | entry 2 (done) |
| Oversized body | upstream and its storage | not measured | streamed with backpressure, no limit | entry 6 |
| Many slow connections from one address | N times one of the rows above | N times that | nothing | follow-up, `NOT-YET.md` |
| Slow read: the response read slowly through a small receive window | in addition an upstream connection and the response in flight | not measured | `sendTimeoutSeconds` (30 s), moved by every completed write | entry 8 (done: idle only, by bytes) |

- Slowloris (the name of the original tool, 2009) sends a valid head slowly. A header line now
  and then keeps the server waiting for the end of the head. The edge's codec emits nothing
  before the head is complete, so the trickle does not move any timer (see "Experiment"). The
  bound is the total wait for the head, which is the subject of decision A.
- None of the vectors before the complete head holds an upstream connection. Slow POST and slow
  read do, which is why the bounds of the body (entries 3 and 5) matter for the upstream.
- Slow read is reproduced on a mock ticker (`TimeoutsTest.slowReadIsBoundedByTheIdleTimeoutOnly`),
  not against a real socket. `sendTimeoutSeconds` is an idle timeout, so a client that accepts a
  few bytes before each 30 s elapse holds the connection, the upstream connection and the response
  without end. Entry 8 kept it so (maintainer, 2026-11-30): the client must read for real.
- The number of connections is not bounded per client. One address can hold many connections
  in any of the states above. Limiting it per client address is follow-up work, see "Planned
  improvements".

### The open choices this continues

`request-body-limit-draft.md`, "Slow uploads", leaves open: the default of
`receiveBodyTimeoutSeconds` (off, or on with e.g. 300 s), a minimum upload rate, and the
maintainer's note "slow upload needs a separate investigation. Normal requests without body should
have a more tight timeout. Would an upstream usually give us an error when a body is sent but not
expected, or, would the body always received?". The answers are in the next section and under
"Design decisions".

## Requests without a body (RFC 9110, RFC 9112)

**The edge knows from the head whether a body follows.** RFC 9112 section 6: "The presence of a
message body in a request is signaled by a Content-Length or Transfer-Encoding header field." and
section 6.3, rule 7: "If this is a request message and none of the above are true, then the message
body length is zero." So a head without both fields is the whole request, whatever the method.
This is what `hasBody` already checks. The framing does not depend on the method: a `GET` or
`HEAD` with `Content-Length` or chunked encoding has a body that is framed like a `POST` body
(also measured above for Netty).

**A body in a `GET` is legal framing but has no meaning.** RFC 9110 section 9.3.1: "content
received in a GET request has no generally defined semantics", it "might lead some
implementations to reject the request and close the connection" because of request smuggling; the
same wording is in 9.3.2 (`HEAD`) and 9.3.5 (`DELETE`). For senders: "A client SHOULD NOT generate
content in a GET request unless it is made directly to an origin server" that has indicated
support (9.3.1), and "A user agent SHOULD NOT send a Content-Length header field when the request
message does not contain content" (8.6).

**Would an upstream answer with an error?** Not in general: the RFC allows both. Whether a given
upstream reads, ignores or refuses such a body was not measured here (unverified). Two
consequences hold without it:

- The edge cannot rely on the upstream to cut a slow body short. If the upstream answers before
  the body is complete, the edge already closes the connection once the rest has arrived or after
  the receive timeout (`receive_after_send`), so an early answer of the upstream does help.
- A tighter limit for "requests without a body" needs no method rule: a request without
  `Content-Length` and `Transfer-Encoding` ends with its head, so a tight head limit is the tight
  limit for it. A `GET` with a body is then treated like any request with a body.

## Implementations investigated

All read on 2026-11-26. Quotes are from the pages named; versions as shown on the page.

### NGINX (ngx_http_core_module, page shows no version)

- `client_header_timeout`, default 60 s: "If a client does not transmit the entire header within
  this time, the request is terminated with the 408 (Request Time-out) error." A total for the
  head.
- `client_body_timeout`, default 60 s, context includes `location`: "The timeout is set only for a
  period between two successive read operations, not for the transmission of the whole request
  body." An idle body timeout, like `receiveTimeoutSeconds`.
- `keepalive_timeout`, default 75 s, separate from the header timeout.
- No minimum rate and no total body timeout; the 1 MiB default body limit bounds a slow body
  indirectly (see the body limit draft).

### Apache httpd 2.4, mod_reqtimeout (docs/current, "Version 2.4")

- Default `RequestReadTimeout handshake=0 header=20-40,MinRate=500 body=20,MinRate=500`
  ("defaulted to disabled in version 2.3.14 and earlier"; `handshake` "since version 2.4.39").
- `stage=timeout`: "The time in seconds allowed for completing the whole stage". With `MinRate`:
  "whenever data is received, the timeout value is increased according to the specified minimum
  data rate (in bytes per second)", and `timeout-maxtimeout`: "the timeout will not be increased
  above the second value".
- Example: "Allow for 5 seconds to complete the TLS handshake, 10 seconds to receive the request
  headers and 30 seconds for receiving the request body".
- So: header total 20 s, extended by 1 s per 500 bytes up to 40 s; body 20 s, extended by 1 s per
  500 bytes without upper bound. This is the closest model for a minimum rate with a grace time.

### HAProxy 3.2 (`doc/configuration.txt` at tag `v3.2.0`)

- `timeout http-request`: the time to receive a complete request, answered with 408. "By default,
  this timeout only applies to the header part of the request," and "When combined with "option
  http-buffer-request", this timeout also applies to the body of the request.."
- `timeout http-keep-alive`: the wait for the next request; "If this parameter is not set, the
  "http-request" timeout applies". An expired keep-alive closes without an error.
- `timeout client` is the inactivity timeout; for the request phase "it is preferable to set the
  "timeout http-request" to better protect HAProxy from Slowloris like attacks."
- Streaming bodies are bounded only by the idle `timeout client`.

### Envoy (docs for 1.41.0-dev)

- `request_headers_timeout`: "The timer is activated when the first byte of the headers is
  received"; off by default.
- `request_timeout`: "activated when the request is initiated, and is disarmed when the last byte
  of the request is sent upstream"; off by default, the timeouts FAQ says it "is not compatible
  with streaming requests".
- `stream_idle_timeout`, default 5 minutes, ends the stream with 408 "if no upstream response
  header has been received". The FAQ: "strongly recommended for all requests".
- The edge best practices page sets `request_timeout: 300s` and `stream_idle_timeout: 300s`, both
  commented "must be disabled for long-lived and streaming requests"; connection `idle_timeout`
  3600 s. Route level timeouts can override per route.

### Caddy (caddyfile global options, page shows no version)

- `read_header`, default `1m`; `read_body`, default no timeout; `idle` (keep-alive), default 5
  minutes.
- `read_body_idle`, default `1m`: the deadline resets after every successful read, with an
  optional `<min_rate>`, bytes per second averaged from the start of reading the body; no minimum
  by default. `read_body` caps how far it can extend. The page advises: "to mitigate slowloris
  attacks, prefer `read_body_idle`" over a short `read_body`.

### Go net/http (pkg.go.dev, go1.27.4)

- `ReadHeaderTimeout` "is the amount of time allowed to read request headers." Afterwards "The
  connection's read deadline is reset after reading the headers and the Handler can decide what is
  considered too slow" for the body.
- `ReadTimeout` "is the maximum duration for reading the entire request, including the body", and
  "most users will prefer to use ReadHeaderTimeout".
- `IdleTimeout` "is the maximum amount of time to wait for the next request when keep-alives are
  enabled", falling back to `ReadTimeout`.

### Attack catalogues

- OWASP Denial of Service Cheat Sheet: "Define a minimum ingress data rate" and "Define an absolute
  connection timeout"; the caution "A minimum rate set too high can reject legitimate slow
  clients", "setting it too low weakens protection against slow senders."
- CAPEC-469 "HTTP DoS" (version 3.9): "The idea is to keep the HTTP session alive indefinitely
  and then repeat that hundreds of times." Mitigation: "Configure web server software to limit the
  waiting period on opened HTTP sessions".

### Keep-alive and request-phase timeouts (read 2026-11-29)

Defaults from the vendors' documentation and, for the browsers, their sources. The quotes and
URLs are in the research notes of 2026-11-29. Not every page shows a date or version.

| Server or load balancer | Keep-alive wait | Once a request arrives |
| --- | --- | --- |
| Apache httpd 2.4 `KeepAliveTimeout` | 5 s | mod_reqtimeout, see above |
| Node.js `keepAliveTimeout` | 5 s up to v26, 65 s from v27 (nodejs/node#62782) | |
| Jetty 12.1 `idleTimeout` | 30 s | the same idle timeout |
| Tomcat 11 `keepAliveTimeout` | 60 s (`connectionTimeout`; 20 s in the shipped `server.xml`) | |
| AWS ALB `idle_timeout` | 60 s | the same idle timeout, also for uploads |
| NGINX `keepalive_timeout` | 75 s | header 60 s total, body 60 s between reads |
| IIS `connectionTimeout` | 120 s | |
| Traefik v3.8 `idleTimeout` | 180 s | |
| Cloudflare, client to edge | 400 s, fixed | not documented, the request is buffered |
| GCP external ALB | 610 s | sending the request: the backend timeout, 30 s, 408 `client_timed_out` |

| Client | Idle connection kept for |
| --- | --- |
| Chromium | 300 s once used, 60 s unused (preconnect); `net/socket/client_socket_pool.cc` |
| Firefox `network.http.keep-alive.timeout` | 115 s, "a little shorter" than IIS's 120 s |
| curl `CURLOPT_MAXAGE_CONN` | 118 s |
| Go `IdleConnTimeout` | 90 s |
| Safari | not documented (an Apple forum post says about 29 s, unverified) |

- `Keep-Alive: timeout=`: Firefox honours it for HTTP/1 and replaces its 115 s with it.
  Chromium appears to ignore it (inferred from three source files). MDN calls it a hint.
- The close race: a server that closes an idle connection first can meet a request the client
  sends on it at the same moment. AWS recommends a server idle timeout longer than the load
  balancer's ("Otherwise … 502"), and Node added `keepAliveTimeoutBuffer` for it. Browsers retry
  idempotent requests in that case.
- None of these documents a minimum data rate.

### Send-side timeouts (read 2026-11-29)

For entry 8: how the same products bound sending the response to a client that reads slowly. The
pages show no version unless one is named.

- NGINX, `ngx_http_core_module` (nginx.org/en/docs): `send_timeout`, default 60 s, context `http`,
  `server`, `location`: "The timeout is set only between two successive write operations, not
  for the transmission of the whole response. If the client does not receive anything within this
  time, the connection is closed." The page has no total for sending and no minimum send rate;
  `limit_rate` is a maximum ("Limits the rate of response transmission to a client").
- Apache httpd 2.4, `core` `TimeOut`, default 60, server config and virtual host: "When writing
  data to the client, the length of time to wait for an acknowledgment of a packet if the send
  buffer is full." `mod_reqtimeout` covers only reading (see above), so Apache has an idle bound
  only.
- HAProxy 3.2 (`doc/configuration.txt` at tag `v3.2.0`), `timeout client`: "The inactivity timeout
  applies when the client is expected to acknowledge or send data", in HTTP mode also "during the
  response while it is reading data sent by the server." Not set: "An unspecified timeout results
  in an infinite timeout, which is not recommended" (the summary of the page reader says HAProxy
  warns at startup). No total and no rate for sending were found in the parts read.
- Envoy, timeouts FAQ (docs for 1.41.0-dev-d5904b): `stream_idle_timeout` "is the amount of time
  that the connection manager will allow a stream to exist with no upstream or downstream
  activity" and "defends against a peer that does not open the stream window once an entire
  response has been buffered to be sent to a downstream client." `max_stream_duration`: "the
  maximum time that a stream's lifetime will span", a total of the whole exchange; its default was
  not read. The edge best practices page sets `stream_idle_timeout: 300s` ("must be disabled for
  long-lived and streaming requests") and the listener and cluster buffer limits to 32 KiB.
- Caddy, global options `timeouts`: `write` "sets how long to allow a write to a client", "Defaults
  to no timeout". `write_idle`: "The deadline is reset before every write, so large or streamed
  responses, and responses that pause between writes (like server-sent events), are not affected
  as long as each write makes progress", "Defaults to 1m". Its optional `<min_rate>` "works like
  the one for read_body_idle, but for writes to the client", and: "Because the rate is averaged
  from the start of the response, pauses between writes count against it, so avoid it for
  long-lived streaming responses." The allowance is "the idle duration plus the time it would take
  to send the bytes received so far at min_rate" (worded for `read_body_idle`). No minimum rate by
  default.
- Go net/http (pkg.go.dev, go1.27.4): `WriteTimeout` "is the maximum duration before timing out
  writes of the response", a total, restarted when the head of the next request is read; zero or
  negative means none, so it is off in a zero `Server` (the comment as summarised by the page
  reader). `ResponseController.SetWriteDeadline` "sets the deadline for writing the response",
  per request.
- Attack catalogues: the OWASP Denial of Service Cheat Sheet names a minimum ingress rate and an
  absolute connection timeout, nothing on slow reading or a minimum egress rate. The
  `slowhttptest` README (github.com/shekyan/slowhttptest, no version shown) lists "slow read
  (`-X`)" as a supported attack, without describing it.

Netty 4.2.21 facts the bound can use (`javap` on `netty-transport` and `netty-handler`):
`WriteBufferWaterMark.DEFAULT` is 32768 and 65536 bytes (low and high mark);
`ChannelOutboundBuffer` has `totalPendingWriteBytes()` and `currentProgress()`, the bytes written
of the message at the head of the buffer. `IdleStateHandler` with `observeOutput` reads
`current()`, `totalPendingWriteBytes()` and `currentProgress()` in `hasOutputChanged` (`javap -c`),
so it sees progress within one large message, which a write listener does not.

### What they have in common

Every server separates the head from the body. The head gets a total timeout (NGINX 60 s, Apache
20-40 s, HAProxy and Envoy off unless set, Caddy 60 s, Go set by the application). The body gets an
idle timeout, and at most an opt-in total; only Apache (on by default) and Caddy (opt-in) have a
minimum rate. The keep-alive wait is separate from the head timeout in NGINX, HAProxy, Caddy and
Go, and in the GCP load balancer. Browsers keep an idle connection for 115 s (Firefox) or 300 s
(Chromium), longer than most server keep-alive defaults (5-120 s). Only Cloudflare and GCP keep
it longer than the browsers, so there the browser closes first.

For sending, every product has an idle bound (NGINX and Caddy 60 s, Apache 60 s, Envoy 300 s in
its edge example, HAProxy infinite unless set; the edge has 30 s). A total exists only as an
opt-in (Go `WriteTimeout`, Caddy `write`, Envoy `max_stream_duration`), and a minimum send rate
only in Caddy, opt-in and with a warning for streaming responses. None of the products read bounds
a slow reader by default beyond the idle timeout.

## Design decisions

The maintainer ticked these in `TODO.md` (the entry's facts are dated 2026-11-26); the options
not chosen stay listed with their reasons. The open values are in "Implementation plan".

### A. Timeout for the next request head

Today the head shares `receiveTimeoutSeconds` with the body idle time and the keep-alive wait, so it
cannot be tightened without tightening the others. "Timeout" here is a configured value. The
one timer per connection of "Purpose and scope" enforces whichever timeout belongs to the
current phase.

Revised by the maintainer on 2026-11-29 (`TODO.md`): "remove `requestHeadTimeoutSeconds`, one
tight timer for the next request header is enough". The earlier choice, a new
`requestHeadTimeoutSeconds` from the first byte of the head with a separate keep-alive wait
before it, was withdrawn: it needed a handler before the codec and two timers in a row for every
request. The maintainer's reason for one value: a second value adds no protection, because an
attacker who wants to exhaust connections finds the longer wait and uses it.

Reopened the same day. Browsers keep idle connections for 115-300 s, Cloudflare and GCP keep
them open longer than that ("Keep-alive and request-phase timeouts"), and a tight value cuts
browser reuse. The maintainer noted: "probably a tighter timeout during the exchange makes sense
anyhow, to protect upstream resources as well", and asked to weigh "the resources blocked per
idle connection vs. the additional resources for buffering the header until it's complete".

- The upstream is not involved in the head phase: the upstream connection is taken only when the
  head is complete. The phases that hold it, the body and the wait for the response, are bounded
  by entries 3 and 5 and by `httpResponseTimeoutSeconds`.
- The weighing ("Resources of a waiting connection"): idle 22-24 KB, a partial TLS record
  51-54 KB, a partial head 37-41 KB per connection. The costliest state needs no request byte
  and is invisible to the decrypted byte count.

Settled on 2026-11-29 by the maintainer: no separate head timeout, "since the blocked resources
are only double then the idle connection". The costliest waiting state, a partial TLS record
(51-54 KB), holds about twice what an idle connection does (22-24 KB). A separate head timeout
could at most halve the memory an attacking connection holds, and it would not bound the number
of connections at all. For that it would need a byte count before `SslHandler` and a moved task
per request.

- [x] One timeout value for the keep-alive wait and the head: from accept (first request) or from
  the end of the previous response (keep-alive) to the complete head, as today (the HAProxy default
  when `http-keep-alive` is not set). It needs no byte count and no handler before the codec. An
  attacking connection holds at most about 54 KB for this value. The value is also the keep-alive
  timeout browsers see, so it is chosen with browser reuse in mind: it stays
  `receiveTimeoutSeconds`, 30 s (the key choice below). A low value closes idle browser connections
  early, which means more TLS handshakes and the close race.
- Not chosen: a long keep-alive timeout `K`, then a tight timeout `H` from the first raw byte
  received after the previous response. The count would have to come before `SslHandler` (a
  handler before `SniHandler`, or `CountByteIoHandler` moved there). An idle connection
  (22-24 KB) would be held for `K`, a partial record or head (up to about 54 KB) for `H`, and
  the timer would move its task once per request, an exception to "a received part does not
  reschedule it". It gains at most the factor of two above, and the connection count is still
  bounded by `K` alone.
- Not chosen: a head timeout from the first decrypted byte (`CountByteIoHandler` where it is
  now). The partial TLS record would not count as received, so the costliest state would last
  the long keep-alive timeout.

Why the head cannot cost more than a record: the decoder limits (`maxInitialLineLength` 4096
plus `maxHeaderSize` 8192 bytes by default) are below the TLS record size. RFC 8446 section 5.1
allows 2^14 bytes of plaintext per record, and up to 2^14 + 256 bytes of ciphertext. So with the
default limits a partial head never costs as much as a partial record, and the record, not the
head, sets the worst case per waiting connection. The edge cannot lower the record size a client
sends:
- The `record_size_limit` extension (RFC 8449) takes effect only when the client offers it. A
  server can only answer an extension the client sent, so an attacker just leaves it out.
- `max_fragment_length` (RFC 6066) is requested by the client too, and RFC 8449 deprecates it.
- netty-tcnative 2.0.85.Final has no API for either: its `SSL` class (`javap`, 2026-11-29) and
  the strings of its native library have only `SSL_set_max_send_fragment`, which limits the
  records the edge sends.

The worst case per waiting connection therefore stays at about one record, whatever the header
limits are, unless the configured limits are raised above it.

The key of that timeout (the maintainer dropped entry 4 as a timeout change on 2026-11-29):

- [x] `receiveTimeoutSeconds`, as today, default 30 s: no new key, and the `Keep-Alive: timeout=`
  header keeps advertising it. The head is not differentiated from the idle body timeout.
- [ ] A new key for the wait for the next head (name proposed: `keepAliveTimeoutSeconds`), which
  the `Keep-Alive: timeout=` header advertises; `receiveTimeoutSeconds` stays the idle body timeout
  and the `receive_after_send` wait. Ticked before 2026-11-29.

### B. Tighter limit for requests without a body

- [x] Nothing separate: a request without `Content-Length` and `Transfer-Encoding` is complete with
  its head (RFC 9112 6.3), so the head timeout of A is its limit.
- [x] Refuse a body in `GET`, `HEAD` and `DELETE` (400 or 413), allowed by RFC 9110 9.3. Breaks
  APIs that send bodies with these methods (unverified which ones still do) and contradicts the
  transparency rule.

### C. Bound for the body

- [x] Minimum body rate after a grace time, like Apache `MinRate`: the deadline is `grace +
  bytesReceived / minRate` from the complete head, checked when the timer fires, capped by
  `receiveBodyTimeoutSeconds` when that is set. New settings `receiveBodyGraceSeconds` and
  `minReceiveBodyBytesPerSecond`, `0` = off. Counted with the phase `receive_body_rate`.
- [x] The total `receiveBodyTimeoutSeconds` (exists) on by default (e.g. 300 s like the Envoy
  edge example), in addition to the rate. Large uploads over slow links fail.
- [ ] Idle only, as today with `receiveBodyTimeoutSeconds` off.

### D. Per site or per route overrides

The head arrives before the site is known (the `Host` header is part of it), so a head limit can
only be per listener; SNI is known earlier but may differ from the host. Body limits can be per
site or path, since `SiteSelectorHandler` has chosen the site when the body starts.

- [ ] Body limits overridable per site and per path (`SiteConfig`, `PathRouteConfig`), e.g. an
  upload path with a lower minimum rate or a longer total.
- [x] Listener level only (`listen.connection`), as the timeouts are today.

### E. Defaults

Changing a default changes existing setups and is reported as such.

- The timeout for the next request head of A stays `receiveTimeoutSeconds`, 30 s. No
  `requestHeadTimeoutSeconds` (withdrawn 2026-11-29), no new key (entry 4 dropped as a timeout
  change on 2026-11-29).
- [ ] Minimum body rate off by default.
- [x] Minimum body rate on, 500 bytes/s after 20 s grace (Apache default).

### F. Outcome and metric of each refusal

The answer is kept in every option: 408 with `Connection: close` and the outcome
`request_timeout` for a receive timeout, a close and the outcome `response_write_timeout` for a
send timeout. Each refusal is counted once with a fixed phase value.

- [x] Separate phases, named by direction (maintainer, 2026-11-29): "receive" and "send" instead
  of "request" and "response", because in operator text a request is the whole exchange, see
  `doc/glossary.md`, "receive, send". Not "ingress" and "egress": ingress is the client side as
  a whole. One counter `sensepitch_ingress_timeout`, labels `ingress` and `phase`, replaces
  `sensepitch_ingress_receive_timeout`, so the send side fits in:

  | Phase | Before 2026-11-29 |
  | --- | --- |
  | `receive_handshake` | `first_request`, with a 408 written before the handshake; what reached the client was not checked |
  | `receive_head` | `first_request` and `keep_alive` |
  | `receive_body_idle` | counted as `first_request` or `keep_alive`, after the timer of the head it continues |
  | `receive_body_total` | `request_total` |
  | `receive_body_rate` | new, entry 5 |
  | `receive_after_send` | `after_response` |
  | `send_body_idle` | not counted, only the outcome `response_write_timeout` |
  | `send_body_total` or `send_body_rate` | new, entry 8 |

  `receive_head` also counts idle keep-alive connections and preconnects, since the wait and the
  head are one budget.
- [ ] Keep today's phases and add only `body_rate`.

### Size limits (from the body limit draft)

Ticked in the same `TODO.md` entry, researched in
[request-body-limit-draft.md](request-body-limit-draft.md):

- [x] An optional `maxRequestBodyBytes`, off by default, outcome `request_too_large`, listener
  level. Not chosen: no limit at all.
- [x] The header and request line limits configurable in `listen.connection` through
  `HttpDecoderConfig`, Netty's defaults kept. Not chosen: keep them fixed, raise the defaults.

## Implementation plan

Written on 2026-11-28 from the code on `main` at `9752df1`. The entries are ordered; each leaves
the edge working and is usable on its own, with a production effect and a focused acceptance
test. The tests are proposals, nothing here was run.

### Incompatible setup changes of the whole plan

- Done on 2026-11-29, the keys name the direction on the client connection, receive or send
  (`doc/glossary.md`), since in operator text a request is the whole exchange and none of them
  bounds that: `readTimeoutSeconds` is renamed to `receiveTimeoutSeconds`, `writeTimeoutSeconds`
  to `sendTimeoutSeconds`, `requestTimeoutSeconds` to `receiveBodyTimeoutSeconds` and
  `responseTimeoutSeconds` to `httpResponseTimeoutSeconds`, in YAML and in the environment
  variables derived from them. The head stays bounded by `receiveTimeoutSeconds`, not
  differentiated, as decision A settled. The README has the migration note.
- Done on 2026-11-30: `receiveBodyTimeoutSeconds` changes its default from `0` (off) to 300 s: a
  body that takes longer gets 408 (entry 3). The README has the migration note.
- Done on 2026-11-30: a receive timeout on the plain HTTP listener is counted with
  `ingress="plain_http"` instead of `nil_host` (entry 1). The README has the note.
- Done on 2026-11-29: a minimum body rate is on by default, a body that averages under 500
  bytes/s after 20 s gets 408 (entry 5). The README has the migration note.
- Done on 2026-11-29: the counter `sensepitch_ingress_receive_timeout` becomes
  `sensepitch_ingress_timeout`, its
  `phase` values are renamed (decision F), a body idle timeout is counted as `receive_body_idle`
  instead of `first_request` or `keep_alive`, and a write timeout is counted as `send_body_idle`.
  Dashboards and alerts on the counter must change (entry 4).
- Done on 2026-11-30: a body in a `GET`, `HEAD` or `DELETE` request is refused with 400 (entry
  7). The README has the migration note.
- Done on 2026-11-29: the plain HTTP listener closes a connection that does not send a complete
  head in time with a 408; before, it stayed open (entry 1). The README has the note.
- Not incompatible: the decoder limit keys keep Netty's defaults (entry 2), `maxRequestBodyBytes`
  is off by default (entry 6).

All keys are in `listen.connection`. A reload does not apply a change there,
`Proxy.warnAboutRestartOnlyChanges` logs that it "needs a restart", so each entry takes effect at
the next start. YAML
starts from `ConnectionConfig.DEFAULT.toBuilder()` (`RecordConstructor.builder`), so a default
set in `DEFAULT` also applies when `listen.connection` is given with only some keys; code that
calls `ConnectionConfig.builder()`, e.g. `TimeoutsTest`, gets `0` for every key it omits.

### Order and what lands together

| # | Entry | Changes defaults or labels | Waits for |
| --- | --- | --- | --- |
| 1 | receive timeout on the plain HTTP listener, done 2026-11-29; label `plain_http`, done 2026-11-30 | closes stalled connections, a label value | nothing |
| 2 | configurable header and request line limits | no | nothing |
| 3 | `receiveBodyTimeoutSeconds` on by default, 300 s, done 2026-11-30 | default | nothing |
| 4 | timeout counter and phase names, done 2026-11-29 | metric name, labels | nothing |
| 5 | minimum receive body rate, phase `receive_body_rate`, done 2026-11-29 | default, label value | nothing |
| 6 | optional `maxRequestBodyBytes`, done 2026-11-29 | no | nothing |
| 7 | refuse a body in `GET`, `HEAD`, `DELETE` with 400, done 2026-11-30 | behaviour | nothing |
| 8 | bound for a slow read, progress by bytes, done 2026-11-30 | no | nothing |

Entry 4 renamed the counter and all its phases at once, so dashboards changed once. Within entry
5 the rate and its phase value land together. No entry needs another: entry 1 counts with
`receive_head`; entry 5 is capped by
`receiveBodyTimeoutSeconds` only when that is set; entry 7 may reuse the handler of entry 6 if that
landed first.

### 1. A receive timeout on the plain HTTP listener

Implemented on 2026-11-29: `PlainHttpReceiveTimeoutHandler`, installed by
`Proxy#addPlainHttpHandlers` after the codec, schedules one task at accept and cancels it on the
head or the close. Tested in `PlainHttpReceiveTimeoutTest` (no byte, a trickled head, a head in
time, a close before the timeout). The `ingress` label was `nil_host` until 2026-11-30, then
`SanitizeHostHandler.PLAIN_HTTP`, also one of its `SPECIAL_HOSTS`; the test asserts that nothing
is counted under `nil_host`. Decided by the maintainer on 2026-11-30:

- [x] a label value of its own for the plain listener instead of `nil_host`, which also counts
  TLS connections that time out before the client sent its first bytes: `plain_http`, a pseudo
  host name with an underscore like `nil_host`, so it never collides with a real host. A changed
  label value for dashboards that select `nil_host` for the plain listener; a README note.

The description below is the state before.

Read from the code, not measured: `Proxy.bindPlainHttpListener` builds the pipeline from
`TrackIngressConnectionsHandler`, `HttpServerCodec` and `HttpToHttpsRedirectHandler`, which
answers on the head and closes. There is no timer, so a client that connects to `listen.httpPort`
and sends nothing or a partial head holds the connection until the edge shuts down (inferred).
This is the Slowloris attack of "Purpose and scope", on the port that also carries ACME HTTP-01
(Kubernetes item 12).

- Change: bound the time from accept to the complete head by `receiveTimeoutSeconds`, the bound the
  TLS listener has today, and answer 408 with `Connection: close`. Count it in
  `sensepitch_ingress_timeout`, phase `receive_head`; the listener has no
  `RequestLoggingHandler`, so the `ingress` label is `SanitizeHostHandler.NIL_HOST`, unless a
  label value for the plain listener is added.
- One timer: the connection gets one scheduled task, from accept, cancelled when the head is
  complete or the connection closes; the listener answers one request per connection, so bytes
  received meanwhile do not move it and no other deadline exists.
- Acceptance test: an `EmbeddedChannel` with the plain listener's handlers and a `MockTicker`,
  as in `TimeoutsTest`: a partial head, the ticker advanced past the timeout, then 408, closed
  and counted once; a complete head in time gets the redirect as today, and a connection closed
  before the timeout counts nothing. The pipeline must come from the production code, e.g. by
  moving the initializer body into a method the test calls.
- Compatibility: none for clients that send their head at once, which ACME validation does.

### 2. Configurable header and request line limits

Implemented on 2026-11-28: `Proxy#newHttpServerCodec` builds the codec of both listeners from the
two keys; tested in `DecoderFailureHandlerTest` (raised and lowered limits, the plain listener)
and `ConfigTest.headSizeLimitsOfTheConnection` (defaults, YAML, `0` refused). The description
below is the state before.

`Proxy.start()` and `bindPlainHttpListener` add `new HttpServerCodec()`; Netty 4.2.21 has
`HttpServerCodec(HttpDecoderConfig)` and `HttpDecoderConfig.setMaxInitialLineLength` and
`setMaxHeaderSize` (`javap` on `netty-codec-http-4.2.21.Final.jar`, 2026-11-28).

- Change: `listen.connection.maxInitialLineLength` (default 4096) and `maxHeaderSize` (default
  8192), at least 1, checked in the compact constructor; both listeners build their codec from
  them. `DecoderFailureHandler` keeps answering 414 and 431; the README outcome table, which names
  the fixed sizes, names the keys.
- Acceptance test: through the proxy pipeline, as `ProxyOptionsTest.connectionSettings` does, a
  9000-byte header gets 431 with the defaults and 200 with `maxHeaderSize: 16384`; the same for a
  5000-byte request line and 414. A value of 0 is refused at load.
- Compatibility: none, the defaults stay.

### 3. `receiveBodyTimeoutSeconds` on by default

Implemented on 2026-11-30: `ConnectionConfig.DEFAULT` sets 300 s. Tested in `TimeoutsTest`:
`receiveBodyTimeoutDefault300AndNegativeRejected` replaces the check of the former default, and
`trickledBodyGetsTotalTimeoutByDefault` loads a configuration from YAML without the key and sends
a chunked body at 1000 bytes/s, above the minimum rate and never idle: 408 with
`receive_body_total` at 300 s, one scheduled task throughout. The description below is the state
before.

- Change: the default in `ConnectionConfig.DEFAULT`, 300 s (maintainer, 2026-11-30, the value of
  the Envoy edge example); `0` stays the way to switch it off. It bounds the duration whatever the
  speed: an upload larger than 300 s times the client's bandwidth fails, e.g. about 300 MB at
  1 MB/s; at the minimum rate of entry 5 only about 150 KB fit. The
  README's "HTTP 1.1 Connection Management" paragraph and the record doc name the default.
- One timer: the total caps the body's idle timer and schedules no task of its own (done on
  2026-11-29, `TimeoutsTest` counts the scheduled tasks), so turning it on by default adds no
  scheduling per request.
- Acceptance test: `TimeoutsTest.requestTimeoutDefaultOffAndNegativeRejected` becomes a check of the
  new default; a body trickled through a configuration loaded from YAML without the key gets 408
  with phase `receive_body_total` at the default, so the default
  reaches production.
- Compatibility: breaking default, a migration note in the README: uploads that take longer fail
  unless the key is raised or set to `0`.

### 4. Timeout counter and phase names

Done on 2026-11-29, with the key renames of the summary above and the answer to an expired wait
before any byte below; tested in `TimeoutsTest`, the golden files of `MetricsExpositionTest`
regenerated.

Replaces the former entry "A tight timeout for the next request head", dropped by the maintainer
on 2026-11-29: the head and the keep-alive wait stay on `receiveTimeoutSeconds`, no new key, no
change to `Keep-Alive: timeout=` (decision A). What remains of it are the phases of decision F.

- Change: `ProxyMetrics` names the counter `sensepitch_ingress_timeout` instead of
  `sensepitch_ingress_receive_timeout`, and `IngressTimeoutHandler` counts the phase values of
  decision F. The idle body timeout gets a phase of its own, `receive_body_idle`, so it is no
  longer counted as the head phase it follows. The write timeout is counted as `send_body_idle`
  next to its outcome. The class docs of `IngressTimeoutHandler` and `ConnectionConfig`, the
  README paragraph and the `ProxyMetrics` doc of the counter change with it.
- One timer: no change to the scheduling; only the phase value passed when a timeout fires
  differs by the state the handler is in.
- Acceptance test in `TimeoutsTest` with the `MockTicker`: an incomplete head counts
  `receive_head` from accept and from the end of a keep-alive response; a body idle for
  `receiveTimeoutSeconds` counts `receive_body_idle`; the body total counts `receive_body_total`; a
  write timeout counts `send_body_idle`; each once.
- Compatibility: breaking metric name and labels, see the summary above; a migration note in the
  README.
- Settled on 2026-11-29, an expired wait before any byte of a request: browsers open connections
  ahead of use, the MDN page on 408 (last modified 2025-07-04, read 2026-11-28): "some browsers,
  like Chrome and Firefox, use HTTP pre-connection mechanisms", and "Some servers will shut down a
  connection without sending this message." HAProxy closes an expired keep-alive wait without an
  error (see above). Telling "no byte yet" from "a partial head" needs the received byte count, e.g.
  from `CountByteIoHandler`, read when the timer fires, not a second timer.
  - [x] 408 and a count, as today, once TLS is established (maintainer: "if tls is established
    send 408"). Before the handshake is complete there is no TLS session to send an HTTP answer
    through: the connection is closed without a response and counted with the phase
    `receive_handshake`. No byte count is needed, the handshake event decides. Kept over
    "always 408" (maintainer, 2026-11-29): before the ClientHello, `SniHandler` passes writes
    through unchanged (`SslClientHelloHandler.write`, `javap` on Netty 4.2.21), so a 408 would
    go out as plaintext on the TLS port. With the defaults `SniHandler` closes first (10 s
    handshake timeout, `receiveTimeoutSeconds` 30 s); a `receiveTimeoutSeconds` below 10 s
    would reach it.
  - [ ] close without a response and without a count when no byte of the request arrived

### 5. Minimum receive body rate

Implemented on 2026-11-29: `IngressTimeoutHandler` caps its one timer by the rate deadline next to
the total, computed when the timer runs from the bytes counted per `HttpContent`; when the total,
the rate and the idle timeout are due at once, the idle timeout wins, then the total. The keys are
in `ConnectionConfig.DEFAULT`, so a configuration from YAML gets them, while
`ConnectionConfig.builder()` leaves the rate off. Tested in `TimeoutsTest` (the default from YAML
with 10000 bytes at once, 1000 and 400 bytes/s, the total first and at the same time, `0` off, a
request without a body) and `ConfigTest.bodyRateOfTheConnection`. A negative value of either key
is refused at load. The description below is the state before.

Fixed on 2026-11-29 (review of the `minimum-receive-body-rate` turn): the rate deadline counted
the time in which the edge itself holds the client's reads, the wait for the upstream connect
(`DownstreamHandler.augmentHeadersAndForwardRequest` turns `autoRead` off) and the backpressure of
an upstream that does not take the body fast enough (`ForwardHandler.channelWritabilityChanged`).
A fast client behind such an upstream got a `408` with `receive_body_rate`, reproduced in
`TimeoutsTest.upstreamBackpressureDoesNotCountAgainstTheRate` (closed at 30 s of a 35 s pause)
and `upstreamConnectDoesNotCountAgainstTheRate`. Both places now tell `IngressTimeoutHandler`
about the pause with a user event through the client pipeline, which also hands it over to the
client's event loop; the rate deadline is not due during a pause and moves later by its length.
`slowClientAfterBackpressureGetsTheRateTimeout` checks that a pause is credited once. The idle
receive timeout and the total still run during a pause (`idleTimeoutRunsOnDuringBackpressure`),
so an upstream that stalls for `receiveTimeoutSeconds` still ends with a `408` blamed on the
client; see `IDEAS.md`.

- Change: `minReceiveBodyBytesPerSecond` (default 500) and `receiveBodyGraceSeconds` (default 20) in
  `listen.connection`, names proposed, `0` switches the rate off. For a request with a body the
  deadline is the complete head plus `receiveBodyGraceSeconds` plus the received body bytes divided
  by the rate, computed when the timer fires, like Apache's `MinRate`; the bytes are the readable
  bytes of each `HttpContent`. When `receiveBodyTimeoutSeconds` is set, its deadline comes first if
  earlier. Answer 408, phase `receive_body_rate`. The idle body timeout still applies.
- One timer: the rate deadline is a second cap of the body's timer, next to the total of entry
  3, not a task of its own. It moves later with every byte, so it is computed when the task runs,
  and the task schedules itself for the nearest of the idle deadline, the total and the rate
  deadline; no scheduling per received part.
- Acceptance test in `TimeoutsTest` with the `MockTicker`: 10000 bytes at once after the head give a
  deadline of 20 s + 20 s, alive at 39 s and 408 with `receive_body_rate` at 40 s; a body at 1000
  bytes/s completes; with `receiveBodyTimeoutSeconds` below the rate deadline, `receive_body_total`
  fires first; `0` is off. The default is checked through a configuration loaded from YAML.
- Compatibility: breaking default, a migration note in the README: uploads slower than 500
  bytes/s on average after 20 s fail.

### 6. Optional `maxRequestBodyBytes`

Implemented on 2026-11-29: `RequestBodyLimitHandler`, added by `Proxy#addHttpHandlers` after the
`DecoderFailureHandler` only when the key is above `0`, so the default adds no handler. Tested in
`RequestBodyLimitTest` (the limit and one byte over it, the default, a chunked body before and
after the response started, what the upstream gets) and `ConfigTest.bodyLimitOfTheConnection`.
The 413 closes the connection after it, as `DownstreamHandler.completeWithError` does, instead of
reading the rest of the body. The description below is the state before.

- Change: `listen.connection.maxRequestBodyBytes`, `0` (default) is off. A handler after
  `DecoderFailureHandler`: a `Content-Length` over the limit gets 413 with `Connection: close`
  before the upstream is connected and before a body byte is read; a chunked body that exceeds it
  ends the exchange with 413 and `Connection: close` while no response has started, else the
  connection is closed, as `DownstreamHandler.completeWithError` does today. Outcome
  `request_too_large`. RFC 9110 section 15.5.14 (June 2022, read 2026-11-28): 413 "indicates that
  the server is refusing to process a request" whose content is larger than it will process, and
  "the server MAY close the connection". The edge has no `Expect: 100-continue` handling (grep), so
  a refusal at the head comes before the upstream could send `100 Continue`.
- Acceptance test through the proxy pipeline with a static site: `Content-Length` one byte over
  the limit gets 413 and the upstream sees no request; exactly the limit passes; a chunked body
  over the limit gets 413 or a close, never a forwarded last chunk; the outcome counter counts
  `request_too_large`.
- Compatibility: none, off by default. The body limit draft's choices on the refusal of each case
  are answered by this entry.

### 7. Refuse a body in `GET`, `HEAD` and `DELETE`

Implemented on 2026-11-30: `RequestBodyNotAllowedHandler`, shared, added by
`Proxy#addHttpHandlers` after `DecoderFailureHandler` and before `RequestBodyLimitHandler`, uses
`IngressTimeoutHandler.hasBody`. It answers 400 with `Connection: close`, closes the connection
once the 400 is written, like the 413 of entry 6, and replaces itself by a handler that drops
everything read after, so a pipelined request does not pass while the 400 is written. Tested in
`RequestBodyNotAllowedTest`: each method with `Content-Length: 3` and chunked through the
production pipeline (status, log line with method, outcome `completed` and source `edge`, the
outcome counter), `Content-Length: 0`, `POST`, `PUT` and `PATCH` with a body, a pipelined request
during a held 400, and no upstream connect with a `DownstreamHandler`. RFC 9110 sections 9.3.1,
9.3.2 and 9.3.5 (read 2026-11-30): such content "has no generally defined semantics, cannot alter
the meaning or target of the request", with its "potential as a request smuggling attack". The
description below is the state before.

- Change: such a request whose head announces a body (chunked or `Content-Length` above 0, the
  `hasBody` rule of `IngressTimeoutHandler`) is answered before the upstream is connected, with
  `Connection: close`; `Content-Length: 0` is no body and passes. Listener level, before the site
  is selected.
- Acceptance test through the proxy pipeline: `GET`, `HEAD` and `DELETE` with `Content-Length: 3`
  and with chunked encoding are refused and reach no upstream; `Content-Length: 0` and `POST` with
  a body pass; the request log shows the status and outcome.
- Compatibility: breaking for clients that send such bodies (unverified which); a migration note
  in the README.
- The answer, decided by the maintainer on 2026-11-30:
  - [x] 400, outcome `completed` with source `edge`, like the other requests the edge rejects.
    The request is malformed for the edge, not too large: the body may be 3 bytes.
  - [ ] 413, outcome `request_too_large`

### 8. A bound for a slow read

Implemented on 2026-11-30, idle only as decided below: the send timer of `IngressTimeoutHandler`
looks at the head of the channel's `ChannelOutboundBuffer` when it is due. When the message that
was current at the last look was removed or its `currentProgress()` moved, the client took bytes:
the timer moves by `sendTimeoutSeconds` from then instead of firing. A completed write moves it
and takes a new look, as before. Only the head of the buffer is looked at, not
`totalPendingWriteBytes()` as Netty's `IdleStateHandler` with `observeOutput` does, so a message
added at the end, e.g. the empty buffer of `DownstreamHandler`, is no progress, and neither is a
message added to an empty buffer. Still one timer per connection and no task per write; the price
is precision: a stall after a taken byte is noticed between one and two times the timeout after
it. Tested in `TimeoutsTest` with a `SlowSocket` that adds every write to the real outbound buffer
and takes it in steps, as the transport would (`ChannelOutboundBuffer.progress` and `remove`):
`bytesTakenFromALargePartAreProgress` (100000 bytes taken in steps of 10000 every 19 s, open for
190 s, then completed), `noByteTakenForTheSendTimeoutCloses` (closed at 20 s without a byte taken,
at 40 s after a byte taken at 5 s, counted once), `responseNotTakenAtAllCloses`,
`flushWhileNotWritableIsNoProgress` and `slowReadIsBoundedByTheIdleTimeoutOnly` (renamed from
`slowReadIsNotBounded`). Not tested against a real socket. Read in the Netty 4.2.21.Final source on
2026-11-30, not run: `NioSocketChannel.doWrite` calls `in.removeBytes(localWrittenBytes)`, and
`removeBytes` calls `progress(writtenBytes)` for a partly written buffer; the epoll transport was
not read. The description below is the state before.

Added on 2026-11-29 and researched the same day, see "Send-side timeouts" above. Read from the
code, not tested: `IngressTimeoutHandler` starts `sendTimeoutSeconds` (30 s) with the response
and moves it with every completed write (`task.touch()` in the write listener). A client that
keeps its receive window small and accepts a few bytes before each 30 s elapse holds the
connection, the upstream connection and the response without end. Backpressure stops reading from
the upstream while the client channel is not writable, so the upstream connection stays held
(inferred).

What the timer sees today (code read on `main` at `ea1b05a`, Netty facts from `javap`):

- Progress is the completion of a write promise. Netty completes it when the bytes of the message
  were written to the socket, that is, taken by the kernel send buffer, not acknowledged by the
  client (inferred from Netty's transport, not measured). With the send buffer full, a write
  completes only as the client acknowledges data, the event Apache's `TimeOut` waits for.
- A message is one `HttpContent` as the upstream delivered it. A large one written to a slow but
  steady reader completes only at its end, so it can end with `send_body_idle` although bytes flow
  (inferred, not tested). `ChannelOutboundBuffer.currentProgress()` sees that progress, as
  Netty's `IdleStateHandler` with `observeOutput` does.
- While the client channel is not writable (above 64 KiB pending, `WriteBufferWaterMark.DEFAULT`),
  `DownstreamHandler.channelWritabilityChanged` stops reading from the upstream and writes and
  flushes an empty buffer in a loop. That write passes `IngressTimeoutHandler.write`, so its
  completion moves the timer too; it completes after the data queued before it (inferred from the
  order of the outbound buffer), so it should not count as progress of its own. The reproducing
  tests check that writing it does not move the timer; that it completes only after the data
  before it is still inferred, see below.
- What a slow reader holds: the connection, the upstream connection, up to the high water mark in
  Netty's outbound buffer and the kernel send buffer (its size not measured).

Comparison, from "Send-side timeouts":

| Product | Idle bound for sending | Total | Minimum send rate |
| --- | --- | --- | --- |
| NGINX | `send_timeout` 60 s | none | none (`limit_rate` is a maximum) |
| Apache httpd 2.4 | `TimeOut` 60 s, waiting for an ACK | none | none |
| HAProxy 3.2 | `timeout client`, infinite unless set | none found | none found |
| Envoy | `stream_idle_timeout`, 300 s in the edge example | `max_stream_duration`, default not read | none |
| Caddy | `write_idle` 1 min | `write`, off | `write_idle <min_rate>`, off |
| Go net/http | none | `WriteTimeout`, off | none |
| the edge | `sendTimeoutSeconds` 30 s | none | none |

- Reproduced on 2026-11-29 in `TimeoutsTest` with the `MockTicker`, no behaviour changed. A
  `SlowSocket` handler next to the transport holds every write until the test completes it, in
  the order written; the embedded channel would complete each write at once.
  - `slowReadIsNotBounded` (now `slowReadIsBoundedByTheIdleTimeoutOnly`): the upstream delivers
    a head, 10 parts and the last content at once; the test completes one write every 19 s, just
    before the test's `sendTimeoutSeconds` of 20 s.
    The connection is open 190 s after the head, nothing is counted in
    `sensepitch_ingress_timeout` and no outcome is reported. A stall of the full 20 s then closes
    it with `send_body_idle` and `response_write_timeout`, counted once.
  - `flushWhileNotWritableIsNoProgress`: the channel made unwritable (user-defined writability of
    its outbound buffer) makes `DownstreamHandler` stop reading from the upstream and write the
    empty buffer, which the `SlowSocket` holds; the timeout still fires 20 s after the last
    completed write, not after the empty buffer was written.
  - Still inferred, not tested: that Netty completes the empty buffer only after the data queued
    before it (the `SlowSocket` completes in order by construction; on the embedded channel the
    flush loop would complete it at once and spin), and when a real socket completes a write.
- Change, decided by the maintainer on 2026-11-30 (one bound or none; each caps the write timer and
  schedules no task of its own, one timer per connection):
  - [x] idle only, as today, like NGINX, Apache and HAProxy; the README names the limit. No
    compatibility change. A trickling reader stays possible, but it must read for real to keep
    the connection, and the counting of bytes below keeps a slow but steady reader alive.
  - [ ] a total for sending the response, from the response head, key `sendBodyTimeoutSeconds`
    (proposed), phase `send_body_total`, like `receiveBodyTimeoutSeconds` for the body, Go's
    `WriteTimeout` and Caddy's `write`. Ends long downloads and streamed responses (e.g.
    server-sent events) at the same value as a slow reader.
  - [ ] a minimum send rate after a grace time, keys `minSendBodyBytesPerSecond` and
    `sendBodyGraceSeconds` (proposed), phase `send_body_rate`, like entry 5 and Caddy's
    `write_idle <min_rate>`. Caddy warns that pauses between writes count against it; an upstream
    that pauses (streaming) would hit it unless the time counts only while the client channel is
    not writable, which no product read does (a variant, not verified).
- The default of the chosen bound: none, the idle `sendTimeoutSeconds` keeps its default.
- What counts as progress for the idle timer, decided by the maintainer on 2026-11-30:
  - [ ] completed writes, as today
  - [x] the bytes taken from Netty's outbound buffer (`currentProgress()`), so a large part to a
    slow but steady reader is not cut off by the idle timeout
- Compatibility: none, a slow but steady reader of a large part is no longer cut off by the
  idle timeout. The empty buffer `DownstreamHandler` writes while the channel is not writable must
  not count as progress (`flushWhileNotWritableIsNoProgress`).

## Alternatives considered

- A per-method timeout (shorter for `GET`): the method says nothing about the framing, RFC 9112
  frames by the header fields, so a method rule would only add a second, less exact signal.
- Buffering the whole body before connecting the upstream (NGINX's default, HAProxy's
  `http-buffer-request`): bounds the upstream side, but contradicts streaming with backpressure and
  costs memory; rejected in the body limit draft.

## Limitations

- The experiment ran the codec and the handler on an `EmbeddedChannel` without TLS; the TLS
  handshake timeouts are read from the bytecode, not measured.
- Which upstreams refuse a body in a `GET` was not measured.
- Not verified: Safari's idle time, whether Chromium ignores `Keep-Alive: timeout=`, Cloudflare's
  and GCP's header timeouts, and whether their idle timeout also runs during a request.
- The memory measurement ran on one machine with one client on the same host, with the
  allocator in the state the fat JAR leaves it. The bytes per connection are an order of
  magnitude, not a constant.
- The head sizes and the single burst behaviour in "How a request head arrives" are inferred
  from protocol knowledge, not measured on real traffic.
- Unread sources: the OWASP Slowloris attack page (`owasp.org/www-community/attacks/Slowloris`
  redirects to `community.owasp.org/attacks/Slowloris`, which answered 404);
  `httpd.apache.org/docs/2.4/mod/mod_reqtimeout.html` answered 404, `docs/current` was read
  instead; the HAProxy HTML manual was cut off before the timeout keywords by the page reader, the
  plain text at tag `v3.2.0` was read instead. RFC 9110 sections 15.5.9 (408) and 15.5.14 (413)
  were read on 2026-11-28 for the implementation plan.
- The plan's entry 1 (no timer on the plain HTTP listener) is read from the code, not measured.
- Entry 8 (slow read) is reproduced and implemented on a mock ticker with a stand-in for the
  socket that feeds Netty's outbound buffer, not against a real socket or a real slow client. Its
  research read documentation only, no product was run against a slow reader; HAProxy's
  `configuration.txt` was read in parts, so a send bound elsewhere in it is not excluded. The
  default of Envoy's `max_stream_duration` and the size of the kernel send buffer were not read.
- HTTP/1.1 only; HTTP/2 and QUIC (`NOT-YET.md`) have their own flow control.

## Planned improvements

All entries of "Implementation plan" are done (2026-11-30); the `TODO.md` entry "Slow clients and
large requests" was removed with the last of them.

A cap on the concurrent connections per client address, against many slow connections from one
address, is follow-up work: `NOT-YET.md`, "Many slow connections from one client address" under
"Ingress, HTTP".
