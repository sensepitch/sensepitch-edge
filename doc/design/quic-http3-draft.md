# HTTP/3 over QUIC to the clients (draft)

Draft for the `TODO.md` entry "QUIC support, HTTP/3 to the clients". It covers a third listener
next to the TLS listener and the plain HTTP listener of
[`Proxy#bindListeners`](../../src/main/java/org/sensepitch/edge/Proxy.java), configured in
[`ListenConfig`](../../src/main/java/org/sensepitch/edge/ListenConfig.java), and how its
requests would reach the request pipeline of
[`Proxy#addHttpHandlers`](../../src/main/java/org/sensepitch/edge/Proxy.java). It is research
only: nothing is built yet, the choices below are open (`- [ ]`) for the user, and the order of
the work is in `TODO.md`. The sources were read on 2026-11-29; quotes are verbatim.

## Purpose and scope

Browsers try HTTP/3 when a server advertises it. The edge speaks HTTP/1.1 over TLS only today
(no ALPN, see [encrypted-transport.md](encrypted-transport.md)). The entry asks for HTTP/3 on by
default with a `quic.disable` switch, IT tests with a minimal Netty client, and the benchmark run
twice, with HTTP/1.1 and with QUIC (`shb` speaks HTTP/3, see
[the benchmark](../../performance-test/benchmark/README.md)).

Bounds that already hold:

- Encrypted transport stays an invariant ([encrypted-transport.md](encrypted-transport.md)).
  QUIC always runs TLS 1.3, so this rule is met. But `Proxy#addHttpHandlers` checks it by looking
  for an `SslHandler`, and a QUIC stream has none (see "Fitting a QUIC stream into the request
  pipeline").
- The user owns the dependency set. QUIC and HTTP/3 need artifacts that `pom.xml` does not
  declare and the offline Maven cache does not hold (checked 2026-11-29: `io/netty` in the cache
  has no `quic` or `http3` artifact). So every step that compiles against them waits for the user.
- HTTP/1.1 to the upstream stays as it is. HTTP/3 is only for the client side.

## Overview

The facts the plan rests on, each with its source. "Inferred" marks what was not verified.

| Question | Answer | Source |
|---|---|---|
| Netty artifacts | `netty-codec-http3`, which needs `netty-codec-classes-quic` and the native `netty-codec-native-quic` | Maven Central POM 4.2.21.Final |
| Native platforms | linux-x86_64, linux-aarch_64, osx-x86_64, osx-aarch_64, windows-x86_64 | Maven Central listing |
| glibc or musl | the Linux builds load on both; quiche and BoringSSL are bundled | codec-native-quic README |
| Requests as `HttpObject` | yes, `Http3FrameToHttpObjectCodec` | Netty source 4.2.21.Final |
| Connection headers | dropped by the codec on the way out (`Connection`, `Keep-Alive`, `Transfer-Encoding`, ...) | Netty `HttpConversionUtil` |
| Client address on a stream | not an `InetSocketAddress`; it is `parent().remoteSocketAddress()`, and it may change | Netty `QuicStreamChannel`, `QuicChannel` |
| SNI | `QuicSslContextBuilder.buildForServerWithSni(Mapping)` | Netty source |
| Discovery | `Alt-Svc` response header (RFC 7838, RFC 9114 3.1.1) or HTTPS DNS record (RFC 9460) | RFCs |
| Address validation | Netty uses no tokens unless a `QuicTokenHandler` is set | Netty `QuicServerCodecBuilder` |

The planned shape, inferred from the Netty classes above and not built:

```text
UDP listen.httpsPort (the same port number as TCP)
  └── QuicServerCodec (Http3.newQuicServerCodecBuilder, QuicSslContext with SNI, token handler)
      └── QuicChannel per connection: Http3ServerConnectionHandler, TrackIngressConnections
          └── QuicStreamChannel per request
              └── Http3FrameToHttpObjectCodec(isServer = true)
                  └── the request pipeline of Proxy#addHttpHandlers, adapted
```

## Design decisions

All decisions are open. Each lists the options and what the sources say; the user picks.

### Dependencies (for the user)

`netty-codec-http3` 4.2.21.Final is on Maven Central (published 2026-11-16, the same day as the
rest of Netty 4.2.21.Final). Its POM has no `<profiles>`. It declares compile dependencies on
`netty-codec-http`, `netty-transport` and `netty-codec-classes-quic`, and **runtime**
dependencies on `netty-codec-native-quic` with each of the five classifiers. The classifier jars
are 1.6 to 2.9 MB each, about 12.3 MB together (listing of
`repo1.maven.org/maven2/io/netty/netty-codec-native-quic/4.2.21.Final/`). So declaring only
`netty-codec-http3` brings the native code of all platforms into the shaded JAR.

- [ ] declare `netty-codec-http3` only, and accept the native jars of all five platforms
- [ ] declare `netty-codec-http3` and exclude `netty-codec-native-quic`, then add it back with
  the classifiers `linux-x86_64` and `linux-aarch_64` only (plus `osx-aarch_64` for development
  on a Mac, if wanted)

The native artifact "bundles both [quiche and BoringSSL], compiled from pinned commits, so no
system QUIC or TLS library is required at runtime" (codec-native-quic README at the
`netty-4.2.21.Final` tag). Its Linux builds "are built so that they load under musl". The OCI
image is glibc Ubuntu (`eclipse-temurin:25-jre`, see the `Dockerfile`), which netty-tcnative
already needs. So the image needs no change. This is inferred from the README and not tested:
nothing is in the offline cache to load.

### On by default, or opt-in

The TODO entry proposes on by default with `quic.disable`. What the sources say about defaults:

- Caddy: protocols "Default: `h1 h2 h3`" (caddyserver.com/docs/caddyfile/options).
- NGINX: the module "is not built by default", and it is called "experimental support for
  HTTP/3" (ngx_http_v3_module, 1.25.0 and later, page without a date). A QUIC listener needs
  `listen ... quic`.
- HAProxy: a separate `bind quic4@:443 ssl crt ssl.pem alpn h3` line (HAProxy tutorial "HTTP").
- Envoy: QUIC is on only when the listener has `quic_options`, a `QuicDownstreamTransport` and
  the HTTP/3 codec (Envoy 1.41.0-dev, "HTTP/3 overview").

Consequences for the edge (inferred):

- On by default makes every setup bind a UDP port as well. A setup whose firewall drops UDP 443
  stays working: the HAProxy tutorial says browsers "silently fall back" to TCP.
- A UDP port that is already in use would fail the start. Today only TCP is bound.
- The traffic moves to code that has not run in production, without the operator asking for it.
- [ ] on by default, `listen.quic.disable: true` turns it off (the TODO entry's proposal, like
  Caddy)
- [ ] opt-in, `listen.quic.enable: true` (like NGINX, HAProxy, Envoy); later on by default once
  it ran in production

### The QUIC port and the Alt-Svc header

RFC 9114, section 3.1.1: "An HTTP origin can advertise the availability of an equivalent HTTP/3
endpoint via the Alt-Svc HTTP response header field", with the example `Alt-Svc: h3=":50781"`.
RFC 7838 section 3.1: an entry without `ma` "is considered fresh for 24 hours". Envoy: "clients
such as Chrome will only attempt HTTP/3 if it is explicitly advertised". RFC 9460 lets a DNS
HTTPS record (`alpn=h2,h3`) announce it before the first connection. That is the operator's DNS,
not the edge.

The port in the header is the one the client sees, not the one the edge binds. On Kubernetes the
pod binds 17443, and `hostPort` maps 443 to it (TODO item 9). So the header needs the public port.

What the others do: NGINX and HAProxy leave the header to the operator
(`add_header Alt-Svc 'h3=":8443"; ma=86400';` in the NGINX example, `ma=900` in the HAProxy
tutorial, which says it "can be increased once verified working as expected"). The Envoy and
Caddy pages read here do not say who sets it.

- [ ] the edge adds `Alt-Svc` to every HTTPS response over TCP when QUIC is on, with the port
  from a key (default: `listen.httpsPort`)
- [ ] the operator sets it, e.g. with a response header rule; the edge adds nothing
- [ ] the max age: 86400 (NGINX example), 900 (HAProxy tutorial), or the RFC default of 24 h
  without `ma`
- [ ] whether the edge's own answers (redirects, 404, admission pages) carry it as well, as
  HAProxy's `http-after-response` does

### Keys of `listen.quic`

Proposed key names, all restart-only like the other listener keys:

- [ ] `disable` or `enable` (see above)
- [ ] `port`: the UDP port to bind, default `listen.httpsPort`; NGINX recommends "the same port
  for http/3 and https"
- [ ] `advertisedPort`: the port in `Alt-Svc`, default `port`
- [ ] `altSvcMaxAgeSeconds`
- [ ] `maxConcurrentStreams`: NGINX `http3_max_concurrent_streams` defaults to 128
- [ ] `idleTimeoutSeconds`: QUIC's `max_idle_timeout`; or reuse
  `listen.connection.idleTimeoutSeconds` (simpler, one meaning)
- [ ] `retry`: always, never, or above a number of half-open connections (see the next section)

Later, not now: 0-RTT (NGINX and HAProxy have it off by default, and replayed early data needs
its own decision), GSO and BPF tuning, `SO_RCVBUF`.

### Address validation, amplification and handshake floods

RFC 9000 section 8.1: before the client address is validated, "servers MUST NOT send more than
three times as many bytes as the number of bytes they have received". quiche enforces this (it
is part of the protocol; not checked in the quiche sources). A Retry packet lets the server "defer
the state and processing costs of connection establishment" (8.1.2) until the client has shown it
owns its address, at the cost of one more round trip (inferred from the packet exchange; the
section does not give a number).

In Netty, `QuicServerCodecBuilder.tokenHandler(null)` or no call means "no tokens should be used
at all" (`NoQuicTokenHandler`). The only implementation shipped, `InsecureQuicTokenHandler`, says:
"**This shouldn't be used in production.**" It writes the client address and connection ID
without any crypto, so anyone can forge a token.

Others: NGINX `quic_retry` defaults to `off`. Its `quic_host_key` sets the key for the tokens, and
"By default, a random key is generated on each reload". HAProxy 3.2.28 `tune.quic.retry-threshold`
"Dynamically enables the Retry feature for all the configured QUIC listeners" once that many
connections are half open; "The default value is 100."

- [ ] no Retry at first (like NGINX), and count handshakes to see the need
- [ ] our own `QuicTokenHandler`: an HMAC with a key held in memory, over the address, the
  connection ID and a time; Retry always, or above a number of half-open connections like HAProxy.
  A key per process is enough for a DaemonSet with one pod per node, because a node's address
  always reaches the same pod (inferred).

### Connection migration and the client address

RFC 9000 section 1: "Only clients are able to migrate in this version of QUIC". After a peer
address change, the endpoint must run path validation (section 9). Section 5.2.3 says servers
behind simple load balancers "SHOULD indicate that migration is not supported by using the
disable_active_migration transport parameter".

Netty: `QuicChannel.remoteSocketAddress()` is the UDP address, and "This address might change
over the life-time of the channel". `remoteAddress()` is a `QuicConnectionAddress`. On a
`QuicStreamChannel`, `remoteAddress()` is a `QuicStreamAddress`.

The edge reads `channel.remoteAddress() instanceof InetSocketAddress` in five places:
[`IpTraitsHandler`](../../src/main/java/org/sensepitch/edge/IpTraitsHandler.java),
[`DownstreamHandler`](../../src/main/java/org/sensepitch/edge/DownstreamHandler.java),
[`RequestLoggingHandler`](../../src/main/java/org/sensepitch/edge/RequestLoggingHandler.java),
[`ProtectionBypass`](../../src/main/java/org/sensepitch/edge/ProtectionBypass.java) and
[`DefaultBypassCheck`](../../src/main/java/org/sensepitch/edge/DefaultBypassCheck.java). On a
stream, all of them would quietly see no address: no IP traits, no `bypass.remotes` match, no
client address in the log or to the upstream. That fails open for the bypass. So the mapping step
needs one helper for the client address and a test that every one of the five uses it.

- [ ] the address of the first packet is the client address for the whole connection
  (one lookup per connection, as `IpTraitsHandler` does today; a migrated client keeps its traits)
- [ ] the address is read per request from `remoteSocketAddress()` (follows migration, one lookup
  per request)
- [ ] also send `disable_active_migration` (if Netty's builder offers it; not checked)

### Fitting a QUIC stream into the request pipeline

`Http3ServerConnectionHandler` adds "the [one] `ChannelHandler` that is used for each new request
stream" to every stream pipeline. So it must be a sharable `ChannelInitializer` that builds the
pipeline per stream (inferred from `pipeline.addLast(requestStreamHandler)` in its source).

`Http3FrameToHttpObjectCodec` (4.2.21.Final) emits `HttpRequest`, `HttpContent` and a
`LastHttpContent` at the end of the stream. "For simplicity, it converts to chunked encoding
unless the entire stream" is known, so a request without `Content-Length` gets
`Transfer-Encoding: chunked`. `:authority` becomes `Host`. On the way out it drops `Connection`,
`Keep-Alive`, `Proxy-Connection`, `Transfer-Encoding`, `Upgrade` and `Host`, and ends the stream
with a FIN after the `LastHttpContent`. RFC 9114 section 4.2 says a message with
connection-specific fields "MUST be treated as malformed", so the codec's filter matters. The
`Connection: close` that the edge's handlers set is dropped and does no harm.

What each handler of `addHttpHandlers` needs (inferred from reading them, not tested):

| Handler | On a QUIC stream |
|---|---|
| `TlsSessionHandler.requireTls` | fails: no `SslHandler`; needs a QUIC branch that takes the session from `QuicChannel.sslEngine()` |
| `Ja4Handler` | does not apply: the ClientHello is in QUIC CRYPTO frames, not TLS records; JA4 has its own `q` prefix for QUIC |
| `RequestLoggingHandler`, `IpTraitsHandler`, bypass, `DownstreamHandler` | need the client address helper (above) |
| `IngressTimeoutHandler` | its keep-alive and receive-head rules are per TCP connection; a stream carries one request (RFC 9114 4.1: "A client MUST send only a single request on a given stream") |
| `RequestBodyLimit`, `DecoderFailureHandler`, `SanitizeHostHandler`, routing, protection | work on `HttpObject`s, expected to fit |
| `TrackIngressConnectionsHandler`, shutdown | belong on the `QuicChannel`; graceful shutdown is a GOAWAY (RFC 9114 5.2) |

Per-connection state that the TCP pipeline keeps in handlers (for example the IP traits, lookup
once per connection) moves to an attribute of the parent `QuicChannel`.

### Certificates and reload

`QuicSslContextBuilder.buildForServerWithSni(Mapping<? super String, ? extends QuicSslContext>)`
takes the same kind of mapping as `SniHandler(hostToContext)`. `SslSetup` builds a Netty
`SslContext` per host from PEM files. A `QuicSslContext` is a separate type, built with
`QuicSslContextBuilder.forServer(keyFile, password, certChainFile)` and
`applicationProtocols(Http3.supportedApplicationProtocols())`. So `SslSetup` would build a second
map per certificate bundle. A reload replaces both maps in one state, and the mapping lambda
reads the current state, as `Proxy.hostToContext` does (inferred: that the mapping is asked once
per handshake is not verified).

- [ ] build the QUIC contexts in `SslSetup` next to the TCP ones (one reload path, more memory)
- [ ] build them lazily per host at the first QUIC handshake

## Implementations investigated

All read on 2026-11-29.

- **Netty 4.2.21.Final** (tag `netty-4.2.21.Final`, Maven Central 2026-11-16):
  `Http3FrameToHttpObjectCodec`, `HttpConversionUtil`, `Http3`, `Http3ServerConnectionHandler`,
  `QuicChannel`, `QuicStreamChannel`, `QuicServerCodecBuilder`, `InsecureQuicTokenHandler`,
  `QuicSslContextBuilder`, the codec-native-quic README, and the POMs of `netty-codec-http3` and
  `netty-codec-native-quic`. `Http3.newQuicServerCodecBuilder()` "has preconfigured for HTTP3"
  only the unidirectional stream limits (3 streams, 1024 bytes); everything else is left to the
  caller.
- **NGINX** `ngx_http_v3_module` (since 1.25.0; the page has no date and mentions 1.31.7):
  `http3` on, `quic_retry` off, `quic_gso` off, `http3_max_concurrent_streams` 128, Alt-Svc set
  by the operator.
- **Caddy** global options page: `protocols` "Default: `h1 h2 h3`"; "either HTTP/1.1 or HTTP/3
  can be enabled independently".
- **HAProxy** tutorial "HTTP" (© 2026): `bind quic4@:443 ... alpn h3`, Alt-Svc by the operator
  with `ma=900`; manual 3.2.28 (2026/11/26): `tune.quic.retry-threshold` 100.
- **Envoy** "HTTP/3 overview" (1.41.0-dev): QUIC opt-in per listener; "Hot restart is not
  gracefully handled for HTTP/3 yet"; BPF "strongly advised" with several worker threads; a
  non-zero `downstream_rx_datagram_dropped` means the UDP receive buffer "isn't large enough".
- **RFCs**: 9114 (HTTP/3, June 2022), 9000 (QUIC, May 2021), 7838 (Alt-Svc, April 2016), 9460
  (SVCB/HTTPS, November 2023).
- **Kubernetes** Pod API (current docs; the version selector lists v1.37 last):
  `ContainerPort.protocol` "Must be UDP, TCP, or SCTP. Defaults to "TCP"". A `hostPort` 443
  for UDP is a second port entry next to the TCP one.

## Alternatives considered

- **A QUIC library other than Netty's** (for example a Java QUIC stack without native code):
  dropped. The edge is built on Netty, and Netty's codec shares the `HttpObject` model with the
  rest of the pipeline.
- **HTTP/2 first**: HTTP/2 over TLS is "planned, needs ALPN" in
  [encrypted-transport.md](encrypted-transport.md) and has no TODO entry. The entry asks for
  HTTP/3. Both need the same refactoring: a request pipeline that does not assume one TCP
  connection per sequence of requests. Whichever comes first does that work.
- **QUIC terminated in front of the edge** (a CDN or a load balancer): against the direct node
  ingress of the Kubernetes plan, where the TCP and UDP peer is the client.

## Limitations

- Nothing here was run: the dependencies are not in the offline cache. Every statement about how
  the Netty classes behave together is read from the source, not tested.
- Only the server side towards the clients. The upstream stays HTTP/1.1.
- JA4 for QUIC, 0-RTT, connection migration across nodes and BPF steering are out of scope.
- The HAProxy QUIC TLS library list and HAProxy's `quic-force-retry` were not read.

## Planned improvements

The ordered steps are in `TODO.md`, "QUIC support, HTTP/3 to the clients".
