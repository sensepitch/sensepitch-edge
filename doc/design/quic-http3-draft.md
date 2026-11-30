# HTTP/3 over QUIC to the clients (draft)

Draft for the `TODO.md` entry "QUIC support, HTTP/3 to the clients". It covers a third listener
next to the TLS listener and the plain HTTP listener of
[`Proxy#bindListeners`](../../src/main/java/org/sensepitch/edge/Proxy.java), configured in
[`ListenConfig`](../../src/main/java/org/sensepitch/edge/ListenConfig.java), and how its
requests would reach the request pipeline of
[`Proxy#addHttpHandlers`](../../src/main/java/org/sensepitch/edge/Proxy.java). Nothing is
built yet; the maintainer decided the choices on 2026-11-30, and the order of the work is in
`TODO.md`. The sources were read on 2026-11-29, the split of step 1 on 2026-11-30 (see "Step 1
is split into three parts"); quotes are verbatim.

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
- The user owns the dependency set. QUIC and HTTP/3 need `netty-codec-http3`,
  `netty-codec-classes-quic` and `netty-codec-native-quic`. On 2026-11-29 neither `pom.xml` nor
  the offline Maven cache had them; on 2026-11-30 `pom.xml` declares them (see "Only the two Linux
  native libraries are shipped"), and the offline cache of the agent sandbox holds the three
  artifacts, the native one with the two Linux classifiers. So the steps can compile now.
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

Decided by the maintainer on 2026-11-30. Each section gives what the sources say, then the decision.

### Only the two Linux native libraries are shipped

`netty-codec-http3` 4.2.21.Final is on Maven Central (published 2026-11-16, the same day as the
rest of Netty 4.2.21.Final). Its POM has no `<profiles>`. It declares compile dependencies on
`netty-codec-http`, `netty-transport` and `netty-codec-classes-quic`, and **runtime**
dependencies on `netty-codec-native-quic` with each of the five classifiers. The classifier jars
are 1.6 to 2.9 MB each, about 12.3 MB together (listing of
`repo1.maven.org/maven2/io/netty/netty-codec-native-quic/4.2.21.Final/`). So declaring only
`netty-codec-http3` brings the native code of all platforms into the shaded JAR.

Decided: declare `netty-codec-http3`, exclude `netty-codec-native-quic`, and add it back with the
classifiers `linux-x86_64` and `linux-aarch_64` only, the platforms of the image and the nodes.
Declared in `pom.xml` on 2026-11-30, with shade filters that keep one copy of the license texts,
Maven metadata and native-image configs the two classifier jars share (identical byte by byte).
The fat JAR grew from 19.2 MB to 25.3 MB (`./mvnw package -DskipTests -Dfast`, 2026-11-30), the
two native jars are 2.7 and 2.9 MB. QUIC cannot start on a Mac or Windows development machine;
the TCP listeners are unaffected. Not chosen: all five platforms, or `osx-aarch_64` in
addition.

The native artifact "bundles both [quiche and BoringSSL], compiled from pinned commits, so no
system QUIC or TLS library is required at runtime" (codec-native-quic README at the
`netty-4.2.21.Final` tag). Its Linux builds "are built so that they load under musl". The OCI
image is glibc Ubuntu (`eclipse-temurin:25-jre`, see the `Dockerfile`), which netty-tcnative
already needs. So the image needs no change. On the development machine (Linux x86_64, glibc)
`Quic.ensureAvailability()` succeeds with the fat JAR on the class path (2026-11-30); the image
and aarch64 are not tested.

### Opt-in, `listen.quic.enable`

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
Decided: opt-in, `listen.quic.enable: true`, like NGINX, HAProxy and Envoy; on by default
later, once it ran in production. No setup changes until an operator enables it. Not chosen: on
by default with `listen.quic.disable`, like Caddy.

### The edge sends `Alt-Svc`, on all its HTTPS responses over TCP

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

Decided: when QUIC is enabled, the edge adds `Alt-Svc: h3=":<advertisedPort>"; ma=86400` to
every HTTPS response over TCP, its own answers (redirects, 404, admission pages) included, as
HAProxy's `http-after-response` does: a client whose first response is an admission page learns
it too. The max age is fixed at 86400 (NGINX example), no key. Not chosen: leaving the header to
the operator.

### A minimal set of `listen.quic` keys

Decided, all restart-only like the other listener keys:

- `enable`, default `false` (see above)
- `port`: the UDP port to bind, default `listen.httpsPort`; NGINX recommends "the same port for
  http/3 and https"
- `advertisedPort`: the port in `Alt-Svc`, default `port`; the chart sets 443 next to its
  `hostPort` (Kubernetes item 9)
- `maxConcurrentStreams`, default 128 like NGINX `http3_max_concurrent_streams`

QUIC's `max_idle_timeout` reuses `listen.connection.idleTimeoutSeconds`, one meaning for both
transports (that key does not exist, see "Step 1 is split into three parts"). Not chosen:
`altSvcMaxAgeSeconds` and `idleTimeoutSeconds` as keys of their own, and
a `retry` key before Retry exists (see the next section).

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

Decided: no Retry at first, like NGINX, rather than a round trip more on every connection.
Instead:

- instrument the pending (half-open) handshakes, a gauge, and count the handshakes;
- enforce resource limits on them, so a handshake flood is bounded without Retry;
- keep the design ready for an adaptive Retry under resource pressure, like HAProxy's
  `tune.quic.retry-threshold`: our own `QuicTokenHandler`, an HMAC with a key held in memory over
  the address, the connection ID and a time. A key per process is enough for a DaemonSet with one
  pod per node, because a node's address always reaches the same pod (inferred).

Not chosen: Retry on every connection from the start.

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

Decided: support connection migration, do not send `disable_active_migration`.

- The IP traits are cached on the `QuicChannel` and looked up again only when the client's IP
  address changes, not when only its port changes (a NAT rebinding).
- Each exchange captures the traits current at its start, so one exchange never sees two
  addresses.
- The address used must belong to a validated QUIC path (RFC 9000 section 9): an address the
  client has not yet proven it owns is not used for the traits, the bypass or the log.

Not chosen: the address of the first packet for the whole connection (a migrated client would
keep stale traits), or a lookup per request.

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

### The QUIC contexts are built in `SslSetup`, next to the TCP ones

`QuicSslContextBuilder.buildForServerWithSni(Mapping<? super String, ? extends QuicSslContext>)`
takes the same kind of mapping as `SniHandler(hostToContext)`. `SslSetup` builds a Netty
`SslContext` per host from PEM files. A `QuicSslContext` is a separate type, built with
`QuicSslContextBuilder.forServer(keyFile, password, certChainFile)` and
`applicationProtocols(Http3.supportedApplicationProtocols())`. So `SslSetup` would build a second
map per certificate bundle. A reload replaces both maps in one state, and the mapping lambda
reads the current state, as `Proxy.hostToContext` does (inferred: that the mapping is asked once
per handshake is not verified).

Decided: build the QUIC contexts eagerly in `SslSetup`, next to the TCP ones, from the same
certificate bundles; a reload replaces both maps in one state atomically, one reload path. More
memory per host. Not chosen: building them lazily per host at the first QUIC handshake.

### Step 1 is split into three parts, the switch comes with the listener

Step 1 of `TODO.md` bundled five pieces of work: the QUIC contexts in `SslSetup` with their
reload, the UDP listener, the gauge of the pending handshakes with limits on them, a test client
and a way to switch it on. The accepted turns of this project changed about 200 to 460 lines
each (added plus removed), and step 1 is clearly more. Worse, the switch was in step 4
(`listen.quic` keys), and step 4 waited for step 1: a listener without `listen.quic.enable`
cannot be started from the configuration, so step 1 alone would be dead code.

What the Netty 4.2.21.Final sources say (tag `netty-4.2.21.Final`, read on 2026-11-30):

- No limit on connections or handshakes. `QuicCodecBuilder` and `QuicServerCodecBuilder` have
  no such option; the nearest are `activeConnectionIdLimit` (connection IDs, not connections)
  and `datagram(recvQueueLen, sendQueueLen)`. `QuicheQuicServerCodec` creates a channel for every
  packet with `if (channel == null && type == QuicPacketType.INITIAL) {` and rejects only on the
  version check, an invalid token, or when `quiche_conn_new_with_tls` fails.
- Defaults that do not serve: `maxIdleTimeout`: "The default value is infinite, that is, no
  timeout is used." `initialMaxData` and `initialMaxStreamsBidirectional`: "The default value is
  0." `Http3.newQuicServerCodecBuilder()` sets only `initialMaxStreamsUnidirectional` and
  `initialMaxStreamDataUnidirectional` (3 and 1024). So the listener must set the idle timeout,
  the data limits and the stream limit itself.
- One event loop per UDP socket: the codec registers each new connection with
  `ctx.channel().eventLoop().register(channel);`, the loop of the datagram channel.
- When a server connection becomes active: `QuicheQuicChannel.handlePendingChannelActive` checks
  `if (state == ChannelState.OPEN && Quiche.quiche_conn_is_established(conn.address())) {` before
  `pipeline().fireChannelActive()`. So `channelActive` means the handshake is complete. On
  success it fires `SslHandshakeCompletionEvent.SUCCESS`, on failure a
  `new SslHandshakeCompletionEvent(cause)`. It has no handshake timeout of its own; the timing is
  quiche's, `quiche_conn_timeout_as_nanos`.
- SNI: `QuicSslContextBuilder.buildForServerWithSni(mapping)` returns
  `forServer(SNI_KEYMANAGER, null).sni(mapping).build()`. Its callback
  `BoringSSLTlsextServernameCallback.selectCtx` calls `mapping.map(serverName)` each time and
  caches nothing; a `null` result makes it `return -1;`.
- `QuicSslContextBuilder.forServer` takes a key file and a chain file, a `PrivateKey` with
  `X509Certificate...`, a `KeyManagerFactory` or a `KeyManager`, but no `InputStream`, unlike the
  `SslContextBuilder.forServer(InputStream, InputStream)` that `SslSetup.createSslContext` uses.
- The client side of a test, from the HTTP/3 example of the tag
  (`codec-http3/src/test/.../example/Http3ClientExample.java`):
  `QuicSslContextBuilder.forClient().trustManager(InsecureTrustManagerFactory.INSTANCE)`,
  `Http3.newQuicClientCodecBuilder()` on a `NioDatagramChannel` bound to port 0,
  `QuicChannel.newBootstrap(channel).handler(new Http3ClientConnectionHandler())`, then
  `Http3.newRequestStream(quicChannel, handler)`, a `DefaultHttp3HeadersFrame` and
  `QuicStreamChannel.SHUTDOWN_OUTPUT` to end the request.
- `Http3ServerConnectionHandler(requestStreamHandler)`: the handler "that is used for each new
  request stream"; `initBidirectionalStream` ends with `pipeline.addLast(requestStreamHandler);`.

A probe, run on 2026-11-30 in the agent sandbox (Linux x86_64, Temurin 25, the jars of the offline
cache, a throwaway program, not committed):

- `Quic.isAvailable()` is `true`; the test JVMs already pass `--enable-native-access=ALL-UNNAMED`.
- A server built as above, with `buildForServerWithSni` over a context from `ssl/test.key` and
  `ssl/test.crt` of the test resources, and the example's client with `InsecureTrustManagerFactory`
  and SNI `example.com` set by `sslEngineProvider(q -> ctx.newEngine(q.alloc(), host, port))`,
  exchanged `GET /` and a fixed `200` on loopback UDP. The mapping was asked once for the
  handshake. The server connection pipeline saw, in order: `handlerAdded` (not active),
  `SniCompletionEvent`, `channelActive`, `SslHandshakeCompletionEvent(SUCCESS)`, and at the end
  `QuicConnectionCloseEvent`, `channelInactive`, `channelUnregistered`.
- A client with the default trust failed the handshake (`CERTIFICATE_VERIFY_FAILED`). The server
  connection saw `handlerAdded`, `SniCompletionEvent`, `QuicConnectionCloseEvent` (error 336) and
  `channelUnregistered`, but neither `channelActive` nor `channelInactive`. When exactly it was
  unregistered was not determined; it printed after a 2.5 s wait, before the end of the program.
- `QuicSslContextBuilder.forServer(PrivateKey, null, X509Certificate...)` worked with the key
  parsed by the JDK (`PKCS8EncodedKeySpec`, `KeyFactory` "RSA") and the chain from
  `CertificateFactory`; Netty's `PemPrivateKey.valueOf(bytes)` failed with "Key protection
  algorithm not found". So the QUIC context can be built from the bytes `SslSetup` already reads.
  An EC key or a non-PKCS#8 PEM (`BEGIN RSA PRIVATE KEY`) was not tried.

Inferred from these, not tested:

- A gauge of the pending handshakes counts up in `handlerAdded` of the connection handler and
  down on the first of `channelActive` or `channelUnregistered`; `channelInactive` alone would
  miss the failed handshakes.
- A limit on pending handshakes has to be the edge's own: close a new connection in
  `handlerAdded` when the gauge is at the limit, and close a connection not active after a
  handshake time. RFC 9000 section 10.1 says the idle timeout is "the minimum of the two
  advertised values" of `max_idle_timeout`, but says nothing about the handshake, so whether
  quiche ends a silent half-open connection by the idle timeout is not known.
- `listen.connection.idleTimeoutSeconds`, named in "A minimal set of `listen.quic` keys", does not
  exist: [`ConnectionConfig`](../../src/main/java/org/sensepitch/edge/ConnectionConfig.java) has
  `receiveTimeoutSeconds`, which bounds the wait for the next request on a keep-alive connection.

Proposed split, each part one turn, reachable from the configuration and tested over loopback UDP
with the Netty client above:

- **1a, listener and switch**: `listen.quic.enable` (default `false`) and `listen.quic.port`
  (default `listen.httpsPort`), restart-only. The UDP listener in `Proxy#bindListeners` with
  `Http3.newQuicServerCodecBuilder()`, the idle timeout, data and stream limits set (the stream
  limit from the decided default 128 until its key), one QUIC context of the default or
  fallback bundle, a fixed answer on every request stream, closed on shutdown. Tests: disabled
  binds no UDP port; enabled, a client completes a request and reads the fixed answer; the
  restart warning; a README note.
- **1b, a QUIC context per host**: `SslSetup` builds a `QuicSslContext` next to each
  `SslContext` from the same bytes, the same exact and wildcard selection, only when QUIC is
  enabled; the listener uses `buildForServerWithSni` with a mapping that reads the current
  state, as `Proxy.hostToContext` does. Tests: two hosts get their own certificates, a reload
  that changes a certificate is served by the next handshake, a key that cannot be converted
  fails the build like a broken file.
- **1c, pending handshakes**: the gauge and its limits as inferred above, counted in
  `ProxyMetrics`, documented in the README metrics table. Tests: a failed handshake returns the
  gauge to 0; with the limit reached a new connection is closed and counted.

Steps 3 to 7 then wait for the part they use: step 4 keeps `advertisedPort` and
`maxConcurrentStreams` and needs 1a only; step 3 needs step 2 as before.

Open choices for the maintainer:

- [ ] The switch: `enable` and `port` move from step 4 into 1a, as proposed; or step 4 lands
  first, with keys that start nothing until 1a.
- [ ] The fixed answer of 1a and 1b, before step 2 runs the request pipeline: `421 Misdirected
  Request` (RFC 9110 section 15.5.20: the client "MAY retry the request, whether or not the
  request method is idempotent", "over a different connection"); `503` ("currently unable to
  handle the request", section 15.6.4); or `404`, as Netty's example server does. No client learns
  about the listener before step 3's `Alt-Svc`, unless the operator publishes `h3` in an HTTPS DNS
  record.
- [ ] The QUIC idle timeout, since `listen.connection.idleTimeoutSeconds` does not exist:
  `listen.connection.receiveTimeoutSeconds`; a fixed value; or a `listen.quic.idleTimeoutSeconds`
  key after all.
- [ ] The QUIC context: built from the bytes `SslSetup` reads (one read, the key parsed as PKCS#8
  RSA or EC, other PEM forms refused when QUIC is on); or `forServer(File, null, File)`, which
  reads the files a second time and may pair a key and a chain of different renewals.
- [ ] The limits of 1c: fixed constants first, keys later; or `listen.quic` keys
  (`maxPendingHandshakes`, `handshakeTimeoutSeconds`) in 1c.
- [ ] The tests: `*IT` classes (failsafe, sequential, like `PlainHttpListenerIT`); or unit tests
  on loopback UDP in surefire.

## Implementations investigated

All read on 2026-11-29.

- **Netty 4.2.21.Final** (tag `netty-4.2.21.Final`, Maven Central 2026-11-16):
  `Http3FrameToHttpObjectCodec`, `HttpConversionUtil`, `Http3`, `Http3ServerConnectionHandler`,
  `QuicChannel`, `QuicStreamChannel`, `QuicServerCodecBuilder`, `InsecureQuicTokenHandler`,
  `QuicSslContextBuilder`, the codec-native-quic README, and the POMs of `netty-codec-http3` and
  `netty-codec-native-quic`. `Http3.newQuicServerCodecBuilder()` "has preconfigured for HTTP3"
  only the unidirectional stream limits (3 streams, 1024 bytes); everything else is left to the
  caller.
- **Netty 4.2.21.Final**, read on 2026-11-30 for the split of step 1: `QuicCodecBuilder`,
  `QuicServerCodecBuilder`, `QuicheQuicServerCodec`, `QuicheQuicChannel`, `QuicSslContextBuilder`,
  `QuicheQuicSslContext`, `BoringSSLTlsextServernameCallback`, `Http3`,
  `Http3ServerConnectionHandler`, `Http3ClientConnectionHandler` and the example
  `Http3ClientExample` and `Http3ServerExample` under `codec-http3/src/test`.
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
- **RFCs**: 9114 (HTTP/3, June 2022), 9000 (QUIC, May 2021; section 10.1 read again on
  2026-11-30), 7838 (Alt-Svc, April 2016), 9460 (SVCB/HTTPS, November 2023), 9110 (HTTP
  Semantics, June 2022; sections 15.5.20 and 15.6.4 read on 2026-11-30).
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

- Nothing here was run beyond loading the native library and the loopback probe of "Step 1 is
  split into three parts" (one request, one failed handshake). Every other statement about how
  the Netty classes behave together is read from the source, not tested.
- Only the server side towards the clients. The upstream stays HTTP/1.1.
- JA4 for QUIC, 0-RTT, Retry, connection migration across nodes and BPF steering are out of
  scope of the first version.
- The HAProxy QUIC TLS library list and HAProxy's `quic-force-retry` were not read.

## Planned improvements

The ordered steps are in `TODO.md`, "QUIC support, HTTP/3 to the clients".
