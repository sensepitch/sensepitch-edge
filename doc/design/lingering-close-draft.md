# Closing a connection in stages after an early answer (draft)

**Draft, decided by the maintainer on 2026-11-30, implemented on 2026-11-30.** This is the
research for the `TODO.md` entry "Close a connection in stages after an early answer" under
"Ingress, HTTP", now done. It covers how the edge closes a client connection after a response
that ends the connection while the client may still be sending: the closing answers of
[`IngressTimeoutHandler`](../../src/main/java/org/sensepitch/edge/IngressTimeoutHandler.java),
[`DownstreamHandler`](../../src/main/java/org/sensepitch/edge/DownstreamHandler.java),
[`ExceptionHandler`](../../src/main/java/org/sensepitch/edge/ExceptionHandler.java),
[`DecoderFailureHandler`](../../src/main/java/org/sensepitch/edge/DecoderFailureHandler.java) and
[`HttpToHttpsRedirectHandler`](../../src/main/java/org/sensepitch/edge/HttpToHttpsRedirectHandler.java),
the pipelines built by [`Proxy`](../../src/main/java/org/sensepitch/edge/Proxy.java)
(`addHttpHandlers`, `addPlainHttpHandlers`), the shutdown drain of
[`TrackIngressConnectionsHandler`](../../src/main/java/org/sensepitch/edge/TrackIngressConnectionsHandler.java)
and the timeouts in
[`ConnectionConfig`](../../src/main/java/org/sensepitch/edge/ConnectionConfig.java). Line numbers
refer to `main` at ea1b05a unless a branch is named.

**Implemented on 2026-11-30, the first step of the plan:**
[`LingeringClose`](../../src/main/java/org/sensepitch/edge/LingeringClose.java) closes in stages
with the decided bounds as constants (2 s idle, 10 s total, 2 MiB), counted with the phase
`linger`; a channel that is no `DuplexChannel` is closed at once. On the TLS listener
`IngressTimeoutHandler` decides when the connection ends after a response: it lingers when the
request was not complete (a body still expected, a head or body the codec could not decode, a
`408`), which replaces the `closeAfterRequest` drain and its phase `receive_after_send`. The
handlers that wrote a closing answer with `ChannelFutureListener.CLOSE` use `LingeringClose.CLOSE`,
which leaves a lingering connection alone. On the plain HTTP listener the `408` lingers, and the
redirect or `400` lingers when the request announces a body or its head could not be decoded. With
TLS a `close_notify` (`SslHandler.closeOutbound`) precedes `shutdownOutput`. The client's FIN
closes the channel through Netty's default (no `ALLOW_HALF_CLOSURE`). The unit tests run on
`HalfClosableEmbeddedChannel`, a test `EmbeddedChannel` that implements `DuplexChannel`
(`LingeringCloseTest`, `LingeringCloseSitesTest`); the `earlyAnswer...` tests of
`PlainHttpListenerIT` are turned around.

**Implemented on 2026-11-30, the second step:** the bounds are the `listen.connection` keys
`lingerIdleSeconds`, `lingerTotalSeconds` and `lingerMaxBytes` of
[`ConnectionConfig`](../../src/main/java/org/sensepitch/edge/ConnectionConfig.java), restart-only
like the other keys there, with the decided defaults preset in `ConnectionConfig.builder()` and so
in `DEFAULT` and in YAML without the keys. A negative value refuses the configuration; `0` in any of
the three switches the staged close off, the connection is closed at once as before the first step.
On the shutdown drain (`TrackIngressConnectionsHandler.drain`) `LingeringClose` closes a lingering
connection at once, not counted, after passing the event on; the drain marks the channel, so an
answer that completes later closes at once instead of lingering. Tests: `LingeringCloseTest`
(bounds other than the defaults, `0`, the shutdown), `LingeringCloseSitesTest` (the keys through
`Proxy` on both listeners), `ConfigTest` and `ConfigReloadTest`. The plan is complete. The
description below is the state before.

## Purpose and scope

When a server closes a TCP socket that still has received data it has not read, the TCP stack
sends a reset (RST) instead of a normal FIN. RFC 9112 section 9.6 (June 2022, read 2026-11-29)
describes the consequence:

> If a server performs an immediate close of a TCP connection, there is a significant risk that
> the client

> will not be able to read the last HTTP response.

> the reset packet might erase the client's unacknowledged input buffers before they can be read

and the remedy:

> To avoid the TCP reset problem, servers typically close a connection in stages.

> First, the server performs a half-close by closing only the write side of the read/write
> connection.

> The server then continues to read from the connection until it receives a corresponding close
> by the client,

> or until the server is reasonably certain that its own TCP stack has received the client's
> acknowledgement

> Finally, the server fully closes the connection.

The edge answers several requests early, before the client has sent everything: a refused head,
a timeout of a stalled body, a redirect of a plain HTTP `POST`, and on unmerged branches a 413
for a body over `maxRequestBodyBytes`. Each of them closes the socket as soon as the response
write completes (`writeAndFlush(..).addListener(CLOSE)` or `ctx.close()` from a listener).
`src/main` has no `shutdownOutput`, `ALLOW_HALF_CLOSURE` or `SO_LINGER` (searched on ea1b05a).

Bounds for the design:

- A connection that lingers holds a socket and a slot in the shutdown drain. Lingering must be
  bounded in time and should be bounded in bytes, so a client cannot use it to hold connections
  open (see slow-client protection in
  [slow-client-protection-draft.md](slow-client-protection-draft.md)).
- The answer must still be counted and logged once, as today; lingering changes only how the
  socket ends.
- Unit tests use `EmbeddedChannel` and the simulated clock (`AGENTS.md`, "Testing Guidelines");
  real sockets belong in an `*IT`.

## Overview

### Answers that close while request bytes may still follow

Evidence: read in the code at the named commits. "Unread bytes" means the client may still be
sending when the close happens.

| Answer | Where | Unread bytes | How it closes |
|---|---|---|---|
| 400/414/431 for a head the codec cannot decode | `DecoderFailureHandler.reject`, `DecoderFailureHandler.java:52-61` | the rest of an oversized head and any body | `Connection: close`; the write passes `IngressTimeoutHandler.write`, whose listener closes at once (`IngressTimeoutHandler.java:340-343`) |
| 408 `receive_head`, `receive_body_idle`, `receive_body_total` | `IngressTimeoutHandler.answerRequestTimeout`, `IngressTimeoutHandler.java:191-200` | likely for `receive_body_total` (client still sending), possible for the others | `ctx.writeAndFlush(..).addListener(CLOSE)` |
| 400 "another request is unexpected", 502 upstream closed, other `failExchange` paths | `DownstreamHandler.completeWithError`, `DownstreamHandler.java:260-271`, callers at 120, 240 and 544 | yes when the exchange ends while the body is still being received | `CLOSE` listener; a started response is cut with `ctx.channel().close()` (line 265) |
| 502/504 after an exception | `ExceptionHandler.completeWithError`, `ExceptionHandler.java:187-191` | yes for a 502 during the body; the 504 runs only after the last content | `CLOSE` listener |
| 308 or 400 on the plain HTTP listener | `HttpToHttpsRedirectHandler.writeAndClose`, `HttpToHttpsRedirectHandler.java:93-97` | the whole body of a `POST`, answered on its head | `CLOSE` listener |
| 413 for a `Content-Length` over `maxRequestBodyBytes` | `RequestBodyLimitHandler.refuse` on `claude/optional-max-request-body-bytes` 7c2eaf3 (`:78-91`), on `claude/terminal-request-body-refusal` 06cf9e3 (`:82-94`) and through `completeWithError` on `claude-private/drop-upstream-before-body-413` c920f59 (`:87-106`) | the whole body, refused on the head before any body byte | `CLOSE` listener |
| 413 for a chunked body that crosses the limit | same method | the rest of the body | same |
| 400 for a body the codec cannot decode | `DecoderFailureHandler.rejectBody` on `claude/reject-malformed-chunked-body` 2c543a0 (`:69-76`), through `completeWithError` on `claude-private/drop-upstream-before-body-400` ba4901c (`:72-86`) | the rest of the body | `CLOSE` listener |
| 408 of a stalled body through `completeWithError` | `IngressTimeoutHandler.answerRequestTimeout` on `claude/drop-upstream-before-body-408` 449df51 (`:203-216`) | as above | `CLOSE` listener of `completeWithError` |

### Answers that already read the body before the close

- An early response written by a handler behind `IngressTimeoutHandler` without a `CLOSE`
  listener of its own, while the body is still arriving: the write listener sets
  `closeAfterRequest` (`IngressTimeoutHandler.java:326-338`), the rest of the body is read and
  dropped, and the connection is closed after the `LastHttpContent` (`:245-252`) or after the
  receive timeout without data, counted as `receive_after_send`. This covers an upstream's own
  early answer (e.g. its 413), the challenge of `Deflector`, the redirect of `UnservicedHost`
  (`UnservicedHost.java:85-87`), `SkippingChannelInboundHandlerAdapter.rejectRequest`
  (`:35-39`) and `CookieGate` (`:95-98`). The class doc of `IngressTimeoutHandler` names NGINX's
  `lingering_close` as the reason. Bounds: the idle receive timeout only. The write starts a new
  timer task without the `receiveBodyTimeoutSeconds` cap, so there is no total bound and no byte
  bound once the early response is out.
- A failed upstream connect is answered only after the `LastHttpContent`
  (`forwardLastContentAndFlush`, `DownstreamHandler.java:165`, connect failure at `:200-213`), so
  the body is read first.
- `completeWithError` passes `IngressTimeoutHandler.write` too, so its listener also sets
  `closeAfterRequest`. But the `CLOSE` listener on the same promise closes the channel anyway, so
  the drain of the previous point does not happen for these answers (inferred from the code: both
  listeners sit on one promise, not tested).

### Measurements on this machine (2026-11-29)

Linux 7.0.0-44-generic, loopback, 2 CPUs. The edge is the shaded jar of ea1b05a
(`target/sensepitch-edge-0.1-SNAPSHOT-with-dependencies.jar`), started with a config that has
`listen.httpPort` and a static site. The clients are a Python 3.14 socket client, which writes the
whole request and then reads (like a simple client), and curl 8.18.0, which reads while it sends.
These are throwaway scripts and are not committed.

| Server and answer | Client | Request | Result |
|---|---|---|---|
| edge, plain listener 308 | Python, write all, then read | `POST`, 8 MB body | 30 of 30: write fails (`BrokenPipeError`), the 308 is still read |
| edge, plain listener 308 | Python | `POST`, 1000 byte body | 30 of 30: write ok, 308 read |
| edge, plain listener 308 | curl | `POST`, 8 MB body | 50 of 50: 308, exit code 0 |
| edge, TLS listener 431 | Python with TLS | 60 kB header, 8 MB body | 30 of 30: write fails (`BrokenPipeError`), the 431 is still read |
| edge, TLS listener 431 | Python with TLS | 60 kB header, no body | 30 of 30: write ok, 431 read |
| model server, immediate close, empty 413 | curl | `POST`, 8 MB body | 99 of 100: 413; 1 of 100: no status, exit 55 (send error) |
| model server, immediate close, 1 MB 413 body | curl | `POST`, 8 MB body | 10 of 10: response cut (128-491 kB of 1 MB), exit 56 (receive error) |
| model server, immediate close, 1 MB 413 body | Python | `POST`, 8 MB body | 20 of 20: write reset, response cut |
| model server, half-close, read until EOF (5 s idle) | curl and Python | the same three cases | all complete, no write error |

The model server is a Python socket server that answers on the head the way the edge does:
`sendall` (like a Netty write future, complete when the kernel holds the bytes), then either
`close()` or `shutdown(SHUT_WR)`, read until EOF, `close()`.

What this shows (evidence): on Linux loopback, the edge resets the connection of a client that is
still sending; the client sees a failed write for every large body. The small answers of the edge
were still readable in these runs, because they had reached the client before the reset. When
the response is not yet delivered when the RST is sent, it is lost: 1 of 100 for an empty 413 with
curl, every run for a 1 MB response.

What it does not show (inference): over a real network with latency and loss, the reset arrives
while response segments are still in flight or being retransmitted, so the loss of a small answer
should be more frequent than on loopback. Clients that stop at the first write error, without
reading, report a connection error instead of the status. Neither was measured.

### The reproducing tests (2026-11-29)

[PlainHttpListenerIT](../../src/test/java/org/sensepitch/edge/PlainHttpListenerIT.java) records
the reset with Java sockets on loopback, against the edge started in the test JVM:

- `earlyAnswerResetsAClientStillSending`: a `POST` to the plain listener, the body written in
  64 kB pieces up to 256 MB, read only afterwards. It asserts that a write fails with an
  `IOException` before the body is written.
- `earlyAnswerOnTlsResetsAClientStillSending`: the same on the TLS listener, with a 60 kB header
  that gets the 431.
- `earlyAnswerToASmallBodyIsRead`: the control, a 1000 byte body is written and the 308 read.

The status line is checked only when it can be read; the reset may come first. Ten runs of the
three tests alone passed 10 of 10. With a throwaway print, not committed, the failed write came
after 2.5 MB on the plain listener in every run and after 0.3 to 0.9 MB on the TLS listener, and
the 308 and the 431 were read in all 10 runs. The step that closes in stages turns the two
`earlyAnswer...Resets...` tests around: the write then completes or ends at the byte bound, and
the status is read.

What the tests do not show: a lost answer, which only the model server showed, and anything
beyond loopback. Both stay as measured or inferred above.

## Design decisions

### Lingering is on by default

Like NGINX (`lingering_close on`), Apache httpd, Tomcat (swallows up to 2 MiB) and Envoy
(1000 ms delayed close). The client gets the status instead of a reset. A change of behaviour
that gets a README note, though no client should notice anything but the status. Not chosen: an
opt-in key that keeps the reset as the default.

### Read and drop, bounded by 2 s idle, 10 s total and 2 MiB

The connection shuts down its output after the answer, then reads with reads on and drops what
the client still sends, and closes on the client's FIN or the first bound reached. Keys under
`listen.connection`, restart-only like the other keys there:

- `lingerIdleSeconds`, default 2 (Apache httpd `SECONDS_TO_LINGER`): nothing received for this
  long.
- `lingerTotalSeconds`, default 10: shorter than NGINX's and Apache's 30 s, because the edge
  lingers only after an error answer, not after every response.
- `lingerMaxBytes`, default 2 MiB (Tomcat `maxSwallowSize`): more than this was dropped. Dropped
  bytes cost reading, not memory, but a client on a fast link would otherwise keep the edge busy
  for the whole total.

Not chosen: NGINX's 5 s and 30 s without a byte bound; waiting without reading as Go does
(`CloseWrite`, then 500 ms), simpler, but a client that keeps sending fills the receive buffer and
the final close still resets.

### Only answers to an incomplete request linger, and the `closeAfterRequest` drain

An answer sent while a head or a body is still expected lingers; a close after a complete request
closes at once as today, since nothing of the client is pending. The `closeAfterRequest` drain of
an early response uses the same helper, so it gets the total and byte bound it lacks today. Not
chosen: every closing answer through the helper, including those after a complete request.

### A shutdown closes a lingering connection at once

On `ShutdownEvent.SHUTDOWN` a lingering connection is closed: its response is already written,
so the drain does not wait for it. Not chosen: lingering until its own bounds or the drain
deadline.

### Only the bounds are counted, phase `linger`

A linger that ends by the idle, total or byte bound is counted in `sensepitch_ingress_timeout`
with the phase `linger`. The client's FIN is the normal end and is not counted. Not chosen: a new
counter for every end (FIN included), or no count at all.

The request log and the in-flight gauges are not affected: `RequestLoggingHandler` logs when the
final response's last content is written (its class doc), before lingering starts. The open
connection gauge of `TrackIngressConnectionsHandler` counts the connection until it is closed, as
it should.

## Implementations investigated

All read on 2026-11-29. Quotes are verbatim, split into pieces of at most 125 characters.

### NGINX, `ngx_http_core_module` (current documentation page)

Source: https://nginx.org/en/docs/http/ngx_http_core_module.html. `lingering_close` (since 1.1.0
and 1.0.6), default `on`:

> The default value "on" instructs nginx to wait for and process additional data from a client
> before fully closing a connection,

> but only if heuristics suggests that a client may be sending more data.

> The value "off" tells nginx to never wait for more data and close the connection immediately.

> This behavior breaks the protocol and should not be used under normal circumstances.

`lingering_time`, default `30s`: "the maximum time during which nginx will process (read and
ignore) additional data coming from a client". `lingering_timeout`, default `5s`: "the maximum
waiting time for more client data to arrive. If data are not received during this time, the
connection is closed." No byte bound.

### Apache httpd 2.4

The event MPM page, https://httpd.apache.org/docs/2.4/mod/event.html ("Apache HTTP Server
Version 2.4", no revision date):

> Sometimes the MPM needs to perform a lingering close, namely sending back an early error to the
> client

> while it is still transmitting data to httpd.

> Sending the response and then closing the connection immediately is not the correct thing to do
> since the client

> (still trying to send the rest of the request) would get a connection reset and could not read
> the httpd's response.

The bounds are in the source, `server/connection.c` at tag 2.4.65
(https://raw.githubusercontent.com/apache/httpd/2.4.65/server/connection.c):
`#define MAX_SECS_TO_LINGER 30` and `#define SECONDS_TO_LINGER 2`. `ap_start_lingering_close`
calls `apr_socket_shutdown(csd, APR_SHUTDOWN_WRITE)` ("Shut down the socket for write, which will
send a FIN"), then `ap_lingering_close` reads with a 2 s socket timeout until EOF, until a read
times out, or until 30 s have passed (2 s for a connection noted `short-lingering-close`). A
comment there:

> in a nutshell -- if we don't make this effort we risk causing

> TCP RST packets to be sent which can tear down a connection before

> all the response data has been sent to the client.

### Apache Tomcat 11.0.29

https://tomcat.apache.org/tomcat-11.0-doc/config/http.html ("Version 11.0.29, Nov 9 2026"),
`maxSwallowSize`:

> The maximum number of request body bytes (excluding transfer encoding overhead) that will be
> swallowed by Tomcat for an aborted upload.

> If Tomcat does not swallow the body the client is unlikely to see the response.

> If not specified the default of 2097152 (2 MiB) will be used.

A byte bound and no time bound of its own on that page.

### Go `net/http`, go1.25.4

`src/net/http/server.go` at tag go1.25.4
(https://raw.githubusercontent.com/golang/go/go1.25.4/src/net/http/server.go):
`var rstAvoidanceDelay = 500 * time.Millisecond`, with the comment "rstAvoidanceDelay is the
amount of time we sleep after closing the" "write side of a TCP connection before closing the
entire socket." `closeWriteAndWait` "flushes any outstanding data and sends a FIN packet (if"
"client is connected via TCP), signaling that we're done.", then sleeps for that delay; it does
not read. `conn.serve` calls it when the connection is not reused and
`w.requestBodyLimitHit || w.closedRequestBodyEarly()`, and for the 431 of a head that is too
large. Separately, to keep a connection alive Go reads at most `maxPostHandlerReadBytes = 256 <<
10` unread body bytes, otherwise it answers with `Connection: close`.

### Envoy 1.41 (dev documentation)

`delayed_close_timeout` of the HTTP connection manager,
https://www.envoyproxy.io/docs/envoy/latest/api-v3/extensions/filters/network/http_connection_manager/v3/http_connection_manager.proto
(page header "envoy 1.41.0-dev-d5904b"):

> It is defined as a grace period after connection close processing has been locally initiated

> during which Envoy will wait for the peer to close (i.e., a TCP FIN/RST is received by Envoy
> from the downstream connection)

> The default timeout is 1000 ms if this option is not specified.

The page says progress in writing restarts the timer and 0 turns the delayed close off.

### HAProxy 3.2, not compared

The 3.2 manual (https://docs.haproxy.org/3.2/configuration.html, "version 3.2.28", 2026/11/26)
was opened, but the fetch tool cut the page off before the description of `option nolinger`.
Only the keyword index entry was seen. HAProxy is therefore not part of the comparison; a later
turn can read the entry from `doc/configuration.txt` of a 3.2 tag.

### Netty 4.2.21.Final, the facts a change relies on

Checked with `javap` on `netty-transport-4.2.21.Final.jar` from the offline Maven cache (no
sources jar there):

- `io.netty.channel.socket.DuplexChannel` has `shutdownOutput()`, `shutdownInput()`, `shutdown()`
  and `isOutputShutdown()`. `SocketChannel` extends it, `NioSocketChannel` (the transport `Proxy`
  uses, `NioIoHandler`, `NioServerSocketChannel`) implements it.
- `ChannelOption.ALLOW_HALF_CLOSURE` and `ChannelOption.SO_LINGER` exist; the edge sets neither.
- `AbstractNioByteChannel$NioByteUnsafe.closeOnRead`: on end of input it calls `shutdownInput()`
  and fires `ChannelInputShutdownEvent.INSTANCE` when half-closure is allowed, otherwise it calls
  `close()`; a later read fires `ChannelInputShutdownReadComplete.INSTANCE`. So with the default
  (`ALLOW_HALF_CLOSURE` off), a connection whose output was shut down closes itself when the
  client's FIN arrives, which is the end of lingering the RFC asks for (bytecode read; that the
  synthetic accessor tested there is `isAllowHalfClosure` is inferred).
- `EmbeddedChannel` extends `AbstractChannel` and does not implement `DuplexChannel`: there is no
  `shutdownOutput` on it. A unit test can use a test subclass of `EmbeddedChannel` that
  implements `DuplexChannel` and records the call (inferred, not tried); the reset itself can only
  be seen with real sockets in an `*IT`.
- `SslHandler` has `closeOutbound()` (sends `close_notify` without closing the channel, per its
  name and signature), `sslCloseFuture()` and the close-notify timeouts. Whether the TLS listener
  should send `close_notify` before `shutdownOutput`, and how `SslHandler` treats records read
  after its outbound side was closed, is not verified.

## Alternatives considered

- `SO_LINGER` with a timeout: makes `close()` wait for the send buffer to drain, but does not
  read, so unread input still causes a reset; the Apache httpd comment also says most systems
  block the process on `close()` with it. With 0 it sends a reset on purpose, the opposite of the
  goal.
- Keep reading the body through the codec, as the `closeAfterRequest` drain does: needs no new
  socket call, but the client gets no FIN until the end, decodes every discarded byte and has no
  total bound today. A half-close lets a client that reads the response stop sending.
- Leave it: on loopback the small answers of the edge arrived in all but rare runs, so the cost is
  mostly the client's failed write. Rejected by the maintainer's choice of lingering on by
  default.

## Limitations

- Measured only on Linux loopback; the network case is inferred.
- Lingering cannot help a client that never reads; it only removes the reset.
- The reproducing tests need a body larger than the loopback socket buffers. They try up to
  256 MB; the write failed after at most 2.5 MB on this machine, so a host with much larger
  buffers still fails it long before the limit (inferred).

## Planned improvements

None open; both steps are implemented, see the notes at the top.
