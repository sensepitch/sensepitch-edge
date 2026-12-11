# HTTP/3 over QUIC to the clients

A third listener next to the TLS listener and the plain HTTP listener of
[`Proxy#bindListeners`](../../src/main/java/org/sensepitch/edge/Proxy.java):
[`QuicListener`](../../src/main/java/org/sensepitch/edge/QuicListener.java), configured by
[`QuicConfig`](../../src/main/java/org/sensepitch/edge/QuicConfig.java) under `listen.quic`. Its
requests run the request pipeline of
[`Proxy#addHttpHandlers`](../../src/main/java/org/sensepitch/edge/Proxy.java). The
per-connection state is in
[`QuicConnectionHandler`](../../src/main/java/org/sensepitch/edge/QuicConnectionHandler.java),
the client address of a stream in
[`ClientConnection`](../../src/main/java/org/sensepitch/edge/ClientConnection.java). This
document records why it is built this way; the behaviour is in the class docs and in the README,
"HTTP/3 over QUIC".

The maintainer decided the choices on 2026-11-30 and 2026-12-01, they are marked as decided. The
choices the implementing agent made on 2026-12-01 are marked as proposals for review. The sources
were read on 2026-11-29 and 2026-11-30, the Netty port finding on 2026-12-01; quotes are
verbatim.

## Purpose and scope

Browsers try HTTP/3 when a server advertises it. Before this the edge spoke HTTP/1.1 over TLS only
(no ALPN, see [encrypted-transport.md](encrypted-transport.md)). The `TODO.md` entry asked for
HTTP/3 with a switch, IT tests with a minimal Netty client, and the benchmark run with HTTP/1.1
and with QUIC (`shb` speaks HTTP/3, see
[the benchmark](../../performance-test/benchmark/README.md)).

Bounds:

- Encrypted transport stays an invariant ([encrypted-transport.md](encrypted-transport.md)).
  QUIC always runs TLS 1.3. `Proxy#addHttpHandlers` checks it by looking for an `SslHandler`,
  which a QUIC stream has none of, so the check accepts a QUIC stream as such, see
  [`TlsSessionHandler#requireTls`](../../src/main/java/org/sensepitch/edge/TlsSessionHandler.java).
- The user owns the dependency set. QUIC and HTTP/3 need `netty-codec-http3`,
  `netty-codec-classes-quic` and `netty-codec-native-quic`, declared in `pom.xml` on 2026-11-30.
- HTTP/1.1 to the upstream stays as it is. HTTP/3 is only for the client side.

## Overview

The facts the design rests on, each with its source. "Inferred" marks what was not verified.

| Question | Answer | Source |
|---|---|---|
| Netty artifacts | `netty-codec-http3`, which needs `netty-codec-classes-quic` and the native `netty-codec-native-quic` | Maven Central POM 4.2.21.Final |
| Native platforms | linux-x86_64, linux-aarch_64, osx-x86_64, osx-aarch_64, windows-x86_64 | Maven Central listing |
| glibc or musl | the Linux builds load on both; quiche and BoringSSL are bundled | codec-native-quic README |
| Requests as `HttpObject` | yes, `Http3FrameToHttpObjectCodec` | Netty source 4.2.21.Final |
| Connection headers | dropped by the codec on the way out (`Connection`, `Keep-Alive`, `Transfer-Encoding`, ...) | Netty `HttpConversionUtil` |
| Client address on a stream | not an `InetSocketAddress`; `parent().remoteSocketAddress()` is the sender of the last datagram | Netty `QuicStreamChannel`, `QuicheQuicChannel` |
| SNI | `QuicSslContextBuilder.buildForServerWithSni(Mapping)` | Netty source |
| Discovery | `Alt-Svc` response header (RFC 7838, RFC 9114 3.1.1) or HTTPS DNS record (RFC 9460) | RFCs |
| Address validation | Netty uses no tokens unless a `QuicTokenHandler` is set | Netty `QuicServerCodecBuilder` |

The shape as built:

```text
UDP listen.quic.port (default listen.httpsPort), one socket per event loop, SO_REUSEPORT
  └── QuicCodecDispatcher, shared by the sockets, routes by connection ID
      └── QuicServerCodec per socket (Http3.newQuicServerCodecBuilder, QuicSslContext with SNI)
          └── QuicChannel per connection: QuicConnectionHandler,
              TrackIngressConnectionsHandler, Http3ServerConnectionHandler
              └── QuicStreamChannel per request
                  └── CountByteIoHandler, (Netty's HTTP/3 frame codec), TlsSessionHandler,
                      Http3ErrorForwarder, Http3FrameToHttpObjectCodec, Http3RequestNormalizer
                      └── the request pipeline of Proxy#addHttpHandlers
```

## Design decisions

### Only the two Linux native libraries are shipped

Decided 2026-11-30. `netty-codec-http3` 4.2.21.Final declares **runtime** dependencies on
`netty-codec-native-quic` with each of the five classifiers, 1.6 to 2.9 MB each, about 12.3 MB
together (listing of `repo1.maven.org/maven2/io/netty/netty-codec-native-quic/4.2.21.Final/`).
`pom.xml` excludes it and adds back `linux-x86_64` and `linux-aarch_64`, the platforms of the
image and the nodes, with shade filters that keep one copy of the license texts, Maven metadata
and native-image configs the two classifier jars share (identical byte by byte). The fat JAR grew
from 19.2 MB to 25.3 MB (`./mvnw package -DskipTests -Dfast`, 2026-11-30). QUIC cannot start on
a Mac or Windows development machine; the TCP listeners are unaffected (inferred: the QUIC
contexts need the native library, a start with QUIC enabled fails there; not tried). Not chosen:
all five platforms, or `osx-aarch_64` in addition.

The native artifact "bundles both [quiche and BoringSSL], compiled from pinned commits, so no
system QUIC or TLS library is required at runtime" (codec-native-quic README at the
`netty-4.2.21.Final` tag). The OCI image is glibc Ubuntu (`eclipse-temurin:25-jre`, see the
`Dockerfile`), so it needs no change. On the development machine (Linux x86_64, glibc) the tests
run QUIC over loopback; the image and aarch64 are not tested.

### Opt-in, `listen.quic.enable`

Decided 2026-11-30. What the others do:

- Caddy: protocols "Default: `h1 h2 h3`" (caddyserver.com/docs/caddyfile/options).
- NGINX: the module "is not built by default", and it is called "experimental support for
  HTTP/3" (ngx_http_v3_module). A QUIC listener needs `listen ... quic`.
- HAProxy: a separate `bind quic4@:443 ssl crt ssl.pem alpn h3` line (HAProxy tutorial "HTTP").
- Envoy: QUIC is on only when the listener has `quic_options`, a `QuicDownstreamTransport` and
  the HTTP/3 codec (Envoy 1.41.0-dev, "HTTP/3 overview").

On by default would make every setup bind a UDP port, fail the start when that port is in use,
and move traffic to code that has not run in production, without the operator asking for it.
Opt-in like NGINX, HAProxy and Envoy; on by default later, once it ran in production. Not chosen:
on by default with `listen.quic.disable`, like Caddy.

### The edge sends `Alt-Svc`, on all its HTTPS responses over TCP

Decided 2026-11-30. RFC 9114, section 3.1.1: "An HTTP origin can advertise the availability of an
equivalent HTTP/3 endpoint via the Alt-Svc HTTP response header field". RFC 7838 section 3.1: an
entry without `ma` "is considered fresh for 24 hours". Envoy: "clients such as Chrome will only
attempt HTTP/3 if it is explicitly advertised". NGINX and HAProxy leave the header to the operator
(`add_header Alt-Svc 'h3=":8443"; ma=86400';` in the NGINX example, `ma=900` in the HAProxy
tutorial).

[`AltSvcHandler`](../../src/main/java/org/sensepitch/edge/AltSvcHandler.java) adds
`Alt-Svc: h3=":<advertisedPort>"; ma=86400` to every response of the TLS listener, the edge's own
answers included, next to the HSTS handler: a client whose first response is an admission page
learns it too. The port is the one the client sees, on Kubernetes `hostPort` 443 in front of
17443 (Kubernetes plan item 9), hence `advertisedPort`. Not chosen: leaving the header to the
operator.

Proposal: a value of the upstream is replaced, not kept. The edge is the endpoint the client
talks to, an upstream's announcement would name an endpoint behind it.

### A minimal set of `listen.quic` keys

Decided 2026-11-30 and 2026-12-01, all restart-only like the other listener keys:

- `enable`, default `false`
- `port`, default `listen.httpsPort`; NGINX recommends "the same port for http/3 and https"
- `advertisedPort`, default `port`
- `maxConcurrentStreams`, default 128 like NGINX `http3_max_concurrent_streams`
- `maxPendingHandshakes` and `handshakeTimeoutSeconds`, decided 2026-12-01 as keys (not
  constants); the defaults 1000 and 10 are proposals

The QUIC idle timeout (`max_idle_timeout`) is `listen.connection.receiveTimeoutSeconds`, decided
2026-12-01: the wait for the next request on a keep-alive TCP connection, one meaning on both
transports. `port` and `advertisedPort` are `Integer`, unset until
[`ListenConfig.Builder#build()`](../../src/main/java/org/sensepitch/edge/ListenConfig.java)
derives them, like `RequestLogConfig.drainTimeoutMillis`; therefore `ListenConfig` has no
`DEFAULT` instance any more but a preset `builder()`: the configuration loader starts from
`DEFAULT.toBuilder()` when there is one, and the derived port of the default would no longer
follow a configured `httpsPort`. The loader reads `Integer` like `Long` now.

Netty's defaults do not serve: "The default value is infinite" for `maxIdleTimeout`, "The default
value is 0" for `initialMaxData` and `initialMaxStreamsBidirectional`, so the listener sets them.
The flow control windows, 10 MB per connection and 1 MB per stream, are the values of Netty's
HTTP/3 example (proposal, not measured). The field section limit of HTTP/3 is the sum of
`maxInitialLineLength` and `maxHeaderSize` of the TLS listener, the request line is in the pseudo
headers (proposal).

Later, not now: 0-RTT (NGINX and HAProxy have it off by default, and replayed early data needs
its own decision), BPF steering, `SO_RCVBUF`. GSO and GRO came with the epoll transport, see
[transport.md](transport.md).

### Address validation, amplification and handshake floods

Decided 2026-11-30. RFC 9000 section 8.1: before the client address is validated, "servers MUST
NOT send more than three times as many bytes as the number of bytes they have received"; quiche
enforces this (not checked in the quiche sources). A Retry packet lets the server "defer the state
and processing costs of connection establishment" (8.1.2) at the cost of one more round trip.
Netty's only token handler, `InsecureQuicTokenHandler`, says: "**This shouldn't be used in
production.**" NGINX `quic_retry` defaults to `off`; HAProxy 3.2.28 enables Retry when
`tune.quic.retry-threshold` connections are half open, "The default value is 100."

No Retry at first, like NGINX. Instead the edge instruments and bounds the half-open handshakes,
see the next section, and keeps the design ready for an adaptive Retry with a `QuicTokenHandler`
of its own (an HMAC over the address, the connection ID and a time), `TODO.md` step 5.

### The handshake limits are the edge's own

Netty 4.2.21.Final has no limit on connections or handshakes: `QuicheQuicServerCodec` creates a
channel for every Initial packet and rejects only on the version check, an invalid token, or when
`quiche_conn_new_with_tls` fails. A server connection becomes active only when the handshake is
complete (`QuicheQuicChannel.handlePendingChannelActive` checks `quiche_conn_is_established`). A
failed handshake ends with `channelUnregistered` and no `channelInactive` (probe 2026-11-30).

So [`QuicConnectionHandler`](../../src/main/java/org/sensepitch/edge/QuicConnectionHandler.java)
counts a handshake as pending from `handlerAdded` to the first of `channelActive` and
`channelUnregistered`, closes a new connection at once while `maxPendingHandshakes` are pending,
and closes one that is not active after `handshakeTimeoutSeconds` (RFC 9000 says nothing about a
handshake timeout, whether quiche's idle timeout ends a silent half-open connection is not known).
Every handshake is counted once by outcome, `sensepitch_quic_handshakes_total`; during the
shutdown new connections are closed and counted as `rejected_shutdown`. A failed handshake has no
request, the counter is its only record, no diagnostic line.

### Connection migration and the client address

Decided 2026-11-30: support connection migration, do not send `disable_active_migration`. The
address used must belong to a validated QUIC path (RFC 9000 section 9); the IP traits are cached
on the connection and looked up again only when the IP changes, not on a port change (a NAT
rebinding); each exchange captures the traits current at its start. Not chosen: the address of
the first packet for the whole connection, or a lookup per request.

Built 2026-12-01: `QuicChannel.remoteSocketAddress()` is not validated. Netty sets it to the
sender of every datagram before the packet is decrypted (`QuicheQuicChannel`, `remote = sender;`
before `quiche_conn_recv`), so a forged packet with the right connection ID would move it. The
edge keeps its own client address: the address of the first packet, which the handshake validates
(RFC 9000 section 8.1), then the peer of a path for which quiche reported both `PeerMigrated` and
`Validated`, in either order. Only the last validated peer is kept: when the events of several
paths interleave, the client keeps its previous, validated address. The five places that read
`remoteAddress() instanceof InetSocketAddress` (`IpTraitsHandler`, `DownstreamHandler`,
`RequestLoggingHandler`, `ProtectionBypass`, `DefaultBypassCheck`) take the address from
`ClientConnection`; on a stream they would otherwise see no client, which fails open for the
bypass by address. `QuicListenerIT` migrates a client from 127.0.0.1 to 127.0.0.2 through a
relay: the requests before the validation carry the old address, then the new one with its port.

### Netty reports the port of a path event with swapped bytes

Found 2026-12-01 by the migration test. Netty 4.2.21 writes the port into the `sockaddr` it
passes to quiche in the native byte order: `SockaddrIn.setIPv4` puts `(short) port` into a buffer
of `Quiche.allocateNativeOrder`, which is little-endian on x86. Netty reads the addresses of sent
datagrams back the same way, so the connection's own address is right, but quiche holds the port
swapped and its path events report it so: a peer on port 48875 (0xBEEB) was reported as 60350
(0xEBBE). quiche converts correctly (`std_addr_to_c` uses `port().to_be()`, the C side of Netty
`ntohs`). 4.2.21.Final is the newest release on Maven Central (2026-12-01); not found with
`gh search issues|prs --repo netty/netty` for `QuicPathEvent`, `quiche_path_event`,
`PeerMigrated` and `QUIC migration port`.

Workaround, `QuicConnectionHandler#reportedPeer`: a path event is handled right after the datagram
that caused it, so the connection's address is the event's peer; it is taken when it matches the
event's peer with the port in either byte order, otherwise the event is ignored. It stays right
when Netty is fixed. The report upstream is in `NOT-YET.md`.

### Fitting a QUIC stream into the request pipeline

A stream carries one request (RFC 9114 4.1: "A client MUST send only a single request on a given
stream"), and Netty closes a stream once both sides sent their FIN (`closeIfDone` in
`QuicheQuicStreamChannel`, half closure is on by default). So the request pipeline of
`Proxy#addHttpHandlers` runs per stream unchanged; what the TCP pipeline keeps per connection
moves to the `QuicChannel`.

- TLS: [`TlsSessionHandler`](../../src/main/java/org/sensepitch/edge/TlsSessionHandler.java) takes
  the session of the connection and replays its `SniCompletionEvent` and a successful
  `SslHandshakeCompletionEvent` into the stream when it becomes active. The handlers behind it
  (the receive timeout, the exception handler, the server name of `SanitizeHostHandler`) then see
  a stream like a TLS connection, without a QUIC branch of their own (proposal).
- `Http3FrameToHttpObjectCodec` adds `Transfer-Encoding: chunked` to every request without
  `Content-Length`, a GET included, and its extension headers `x-http3-*`.
  [`Http3RequestNormalizer`](../../src/main/java/org/sensepitch/edge/Http3RequestNormalizer.java)
  holds the head until the first part of the body or the end of the stream and removes the
  marker for a request without a body, and removes the extension headers, so the request looks as
  on TCP and the upstream gets no Netty internals (proposal).
- Request log: the codec presents the request as HTTP/1.1, the version it goes upstream with, so
  the log takes `HTTP/3` from the channel: `network.protocol.version` `3`, `network.transport`
  `quic`. Connection id and request count are those of the QUIC connection (proposal).
- Bytes: `CountByteIoHandler` is the first handler of the stream, before Netty's frame codec, so
  it counts the HTTP/3 frames of the stream; the QUIC overhead is not counted.
- Errors: `Http3FrameToHttpObjectCodec` handles an `Http3Exception` or a `QuicException` itself,
  it logs the first at `ERROR`, per request a client can send, and counts nothing (Netty 4.2.21,
  `Http3RequestStreamInboundHandler.exceptionCaught`; found with an oversized header on
  2026-12-01).
  [`Http3ErrorForwarder`](../../src/main/java/org/sensepitch/edge/Http3ErrorForwarder.java), in
  front of the codec, passes them on behind it to the `ExceptionHandler`, which counts a protocol
  error as `type="http3"` and a stream the client reset as `reset`, without a diagnostic line
  (proposal).
- JA4 does not apply: the ClientHello is in QUIC CRYPTO frames, JA4 has its own `q` prefix for
  QUIC; not built.
- Shutdown: the drain fires its event into the `QuicChannel`; the connection sends a GOAWAY that
  admits the streams opened so far (RFC 9114 5.2), resets a stream with a higher id with
  `H3_REQUEST_REJECTED`, counted in `sensepitch_quic_streams_rejected_total` since it has no
  request log record, and closes with `H3_NO_ERROR` after its last stream. The listener stops
  accepting new connections when the TCP listeners close, and keeps its socket until the drain is
  over: closing the socket would end the open connections abruptly.

### One UDP socket per event loop, dispatched by connection ID

Decided 2026-12-01, after the first benchmark smoke run. `QuicheQuicServerCodec` registers every
new connection on the event loop of the socket that received its Initial packet
(`ctx.channel().eventLoop().register(channel)`, Netty 4.2.21). With one socket, every QUIC
connection, handshake and request stream ran on one thread, while the TCP listener spreads its
connections over all loops of the worker group.

The listener binds one socket per event loop of the worker group on the same port with
`SO_REUSEPORT` (`NioChannelOption.of(StandardSocketOptions.SO_REUSEPORT)`, which the NIO
datagram channel accepts on Linux with JDK 25; tested by `QuicListenerIT`). The kernel picks the
socket by a hash of the client's address, so a client that migrates, or that a NAT rebinds, lands
on another socket whose codec does not know its connection. Netty's `QuicCodecDispatcher`, one
instance shared by the sockets, puts the socket's index into the first two bytes of the
connection IDs the edge issues (20 bytes long) and hands every short header packet to the codec
of that index; an Initial packet stays with the socket that received it. `QuicListenerIT` serves
several clients and still passes the migration case.

The shared state of the listener stays safe across the loops: the counter of pending handshakes
is an `AtomicInteger`, the accepting flag an `AtomicBoolean`; a connection and its streams stay
on one loop. No key: the number of sockets is the number of loops of the TCP listener (proposal,
a key can follow if a setup needs fewer).

Smoke run of the benchmark, 2026-12-01, AMD Ryzen AI 7 PRO 360 (16 cores), 10 connections, 10 KB
responses, cold JVM, 1 s measured, so only the direction counts: the edge over h3 went from 2,844
to 6,857 req/s, its cores from 4.0 to 12.2.

The findings of all runs and profiles of the day are collected in
[quic-performance.md](quic-performance.md).

Quick run with several sockets, same machine and day
(`performance-test/runs/2026-12-01-153049-benchmark-quick`, 108 steps, no errors): the edge over
h3 reaches 31 to 47 % of the req/s of NGINX over h3 and 32 to 52 % of HAProxy, against 46 to 81 %
of NGINX over h1. Its h3 is 47 to 63 % of its own h1 for 0 and 512 bytes, 35 to 51 % for 10 KB,
where a response spans several datagrams; NGINX loses less, e.g. 86 % (0 bytes) and 61 % (10 KB)
at 10 connections without log. Not investigated yet, the candidates: GSO and `recvmmsg`
(parked with epoll), the flow control windows, the dispatcher's hand-over between loops, and the
QUIC codec's per packet work in Java.

Not chosen:

- A BPF program that steers the packets to the socket by connection ID, as NGINX (`quic_bpf`) and
  Envoy do: it needs native code of our own; the dispatcher does it in Java, at the cost of
  handing a packet to another loop when the kernel picked the wrong socket.

The epoll transport with UDP GRO and GSO followed on 2026-12-01 as a change of its own, for the
whole proxy, see [transport.md](transport.md).

### The QUIC contexts are built in `SslSetup`, next to the TCP ones

Decided 2026-11-30: build the QUIC contexts eagerly in `SslSetup`, next to the TCP ones, from the
same certificate bundles; a reload replaces both maps in one state atomically. More memory per
host. Not chosen: building them lazily per host at the first QUIC handshake. The flag is fixed at
startup (`ProxyContext#quicEnabled`), a reload that switches QUIC on warns and builds none.

`QuicSslContextBuilder.forServer` takes key and chain files, JDK objects or a `KeyManager`, but no
bytes. Proposal: [`PemKeys`](../../src/main/java/org/sensepitch/edge/PemKeys.java) parses the
bytes `SslSetup` already read with the JDK, so key and chain never come from two renewals; it
reads what Netty's PEM reader of the TLS context reads without BouncyCastle (PKCS#8, RSA, DSA or
EC), so a bundle the TLS context accepted builds its QUIC context too. Not chosen: `forServer(File,
null, File)`, which reads the files a second time. The SNI callback of BoringSSL asks the mapping
on every handshake and caches nothing; a client without SNI gets the default certificate
(`QuicListenerIT`).

### The tests are ITs on loopback UDP

Decided 2026-12-01: the tests over real UDP are `*IT`
([`QuicListenerIT`](../../src/test/java/org/sensepitch/edge/QuicListenerIT.java), sequential like
`PlainHttpListenerIT`), with the Netty client
[`Http3TestClient`](../../src/test/java/org/sensepitch/edge/Http3TestClient.java). What needs no
QUIC connection is unit tested: the configuration, `PemKeys`, the QUIC contexts of `SslSetup`, the
normalizer, the log fields, the port match. A pending handshake is held by a relay that passes
only the client's first packet, so the test asserts on a frozen state, not on timing.

## Implementations investigated

All read on 2026-11-29 unless stated.

- **Netty 4.2.21.Final** (tag `netty-4.2.21.Final`, Maven Central 2026-11-16):
  `Http3FrameToHttpObjectCodec`, `HttpConversionUtil`, `Http3`, `Http3ServerConnectionHandler`,
  `QuicChannel`, `QuicStreamChannel`, `QuicServerCodecBuilder`, `InsecureQuicTokenHandler`,
  `QuicSslContextBuilder`, the codec-native-quic README, and the POMs. On 2026-11-30:
  `QuicCodecBuilder`, `QuicheQuicServerCodec`, `QuicheQuicChannel`, `QuicheQuicSslContext`,
  `BoringSSLTlsextServernameCallback`, `Http3ClientConnectionHandler` and the examples under
  `codec-http3/src/test`. On 2026-12-01: `QuicheQuicStreamChannel` (`closeIfDone`, no outbound
  buffer), `Http3ControlStreamOutboundHandler` (GOAWAY), `Http3RequestStreamValidationHandler`
  (the client sends no request after a GOAWAY), `SockaddrIn`, `netty_quic_quiche.c`, and quiche's
  `ffi.rs` (`std_addr_to_c`).
- **NGINX** `ngx_http_v3_module` (since 1.25.0; the page has no date and mentions 1.31.7):
  `http3` on, `quic_retry` off, `quic_gso` off, `http3_max_concurrent_streams` 128, Alt-Svc set
  by the operator.
- **Caddy** global options page: `protocols` "Default: `h1 h2 h3`".
- **HAProxy** tutorial "HTTP" (© 2026): `bind quic4@:443 ... alpn h3`, Alt-Svc by the operator
  with `ma=900`; manual 3.2.28 (2026/11/26): `tune.quic.retry-threshold` 100.
- **Envoy** "HTTP/3 overview" (1.41.0-dev): QUIC opt-in per listener; "Hot restart is not
  gracefully handled for HTTP/3 yet"; BPF "strongly advised" with several worker threads.
- **RFCs**: 9114 (HTTP/3), 9000 (QUIC), 7838 (Alt-Svc), 9460 (SVCB/HTTPS), 9110 (HTTP
  Semantics).
- **Kubernetes** Pod API: `ContainerPort.protocol` "Must be UDP, TCP, or SCTP. Defaults to
  "TCP"". A `hostPort` 443 for UDP is a second port entry next to the TCP one.

## Alternatives considered

- **A QUIC library other than Netty's**: dropped. The edge is built on Netty, and Netty's codec
  shares the `HttpObject` model with the rest of the pipeline.
- **HTTP/2 first**: HTTP/2 over TLS is "planned, needs ALPN" in
  [encrypted-transport.md](encrypted-transport.md). The entry asked for HTTP/3.
- **QUIC terminated in front of the edge** (a CDN or a load balancer): against the direct node
  ingress of the Kubernetes plan, where the UDP peer is the client.
- **Step by step** (listener with a fixed answer, then per-host contexts, then limits, then the
  pipeline): split on 2026-11-30, then built in one change on 2026-12-01 by the maintainer's
  choice, so the fixed answer of the first step was never needed.

## Limitations

- A packet the kernel hands to another socket than its connection's, after a migration, is
  passed to the other loop by `QuicCodecDispatcher`. No BPF steering, see "One UDP socket per
  event loop". GSO and GRO only on the epoll transport, see [transport.md](transport.md).
- The send timeout of a stream sees completed writes only: a stream has no outbound buffer whose
  progress could be observed, see `IngressTimeoutHandler`. A write completes when QUIC took it
  within the flow control window.
- A request whose header section exceeds the field section limit, or another HTTP/3 protocol
  error, is ended by Netty's frame codec with an HTTP/3 connection error (`H3_EXCESSIVE_LOAD`
  for the header section); it is not answered with 431 and there is no request log record. It is
  counted, see "Errors" under "Fitting a QUIC stream into the request pipeline".
- No JA4 for QUIC, no 0-RTT, no Retry, no migration across nodes.
- The image and aarch64 are not tested with QUIC; the benchmark runs on x86_64.

## Planned improvements

In `NOT-YET.md`, "QUIC support, HTTP/3 to the clients, the rest": the adaptive Retry, the chart's UDP port,
and the report of the port byte order to Netty.
