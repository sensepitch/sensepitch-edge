# TODO

Open work, grouped by area, one entry per piece of work; finished work is removed, git keeps its
history. An entry from a `TODO`/`FIXME` comment names the class and method it is about.

Current focus (2026-11-21): first fast tests without flakiness, then run the standalone edge on
Kubernetes as the ingress of our own infrastructure, terminating TLS directly on the nodes,
without a provider load balancer. Optional work outside this focus is parked in
[NOT-YET.md](NOT-YET.md), among it the Gateway API controller, the failover endpoints and disk
spool of the request log, and the circuit breaker for upstreams. Bugs and robustness issues stay
here.

Priorities: P1 = fast and reliable tests, bugs, and what the direct node ingress on Kubernetes
needs; P2 = robustness; P3 = the rest. Decisions are recorded in the design documents an entry
links to, not here.

## Bugs

- [ ] Check the nightly workflows, "Flaky tests":
  https://github.com/sensepitch/sensepitch-edge/actions/workflows/flaky-tests.yml and
  https://github.com/sensepitch/sensepitch-edge/actions/workflows/nightly.yml
  - P1: a test that failed in any run of the flaky test hunt, or a failed nightly run, is a bug
    and has priority over all other work here; add an entry below per problem until it is fixed.
    The flaky test summary lists each failed test with the number of runs it failed in; a failed
    nightly run uploads `nightly-test-reports` (kept 7 days). An excessive test that fails is load
    sensitive or a real regression of allocation or timing.
  - See flaky-tests.yml how to get the test result via GitHub CLI
  - Act only on what the workflows reported on the recent run; a failure seen once in a local
    or agent build is not added here. The general remedies are in "Fast tests without
    flakiness" above.

## Kubernetes, direct node ingress

The target: cloud hosts, each with its own public IPv4 and IPv6 address on its network
interface, no NAT and no load balancer in front; certificates come from an ACME client on the
host (HTTP-01), the edge reads its Let's Encrypt directory. On Kubernetes the edge runs as a
DaemonSet on the ingress nodes, binds 80 and 443 on the node addresses, and DNS lists the node
addresses (DNS spreading, see "Exposure variants" in
[1-architecture.md](doc/kubernetes-support/1-architecture.md)). The TCP peer stays the client,
so `bypass.remotes` and the IP traits keep working without PROXY protocol. The edge runs today's
`config.yml` from the [standalone chart](charts/sensepitch-edge/README.md); the Gateway API
controller (Kubernetes items 6 to 8, milestones M1 to M3) is in [NOT-YET.md](NOT-YET.md).

The numbers are kept from the earlier plan, other documents refer to them; missing numbers are
done or merged. Items after item 3 build on its deployment check on a local kind cluster. The
decisions of the items are in [direct-node-ingress.md](doc/design/direct-node-ingress.md).

- [ ] 3. manifests or a minimal Helm chart for a standalone edge: Deployment with probes and
  `terminationGracePeriodSeconds` above `shutdownTimeoutMillis`, Service, PodDisruptionBudget,
  config from a ConfigMap, secrets from Secrets, scrape annotations or ServiceMonitor
  - P1: production on Kubernetes; the node ingress mode is item 9.
  - The standalone chart is in [charts/sensepitch-edge](charts/sensepitch-edge/README.md).
  - Completion requires `helm template` and `kubeconform` validation plus a passing deployment
    test on a local kind cluster, run by a script. Create a disposable single-node kind
    cluster with pinned kind and node image versions. Build the edge image once, load it with
    `kind load docker-image`, and install the chart with `helm upgrade --install --wait` and
    `image.pullPolicy=Never`.
  - Verify pod readiness and HTTPS through the Service. Rotate a mounted Secret and verify the
    running edge uses the new value. Terminate a pod and verify graceful shutdown within
    `terminationGracePeriodSeconds`.
  - Later, not part of completion: run the same script in GitHub Actions on a hosted Ubuntu
    runner.
- [ ] 9. node ingress mode in the chart: DaemonSet on labelled ingress nodes, ports 80 and 443 on
  the node addresses.
  - BLOCKED: requires the passing local kind deployment check of item 3.
  - P1.
  - `hostPort` 80/443 to container ports 17080/17443, `maxSurge: 0`; verify on kind that
    `portmap` keeps the client address, and check whether the clients that matter (e.g. payment
    provider webhooks) retry on a refused connection.
  - The node firewall must let 80 and 443 through.
  - The plain HTTP redirect uses `listen.redirectHttpsPort` (the chart sets 443), not the
    container port 17443; the chart has no `httpPort` yet, item 9 adds it with `hostPort` 80.
- [ ] 12. certificates on Kubernetes, today an ACME client on the host writes the Let's Encrypt
  directory `listen.letsEncrypt` reads.
  - P1.
  - cert-manager with DNS-01, `_acme-challenge` delegated by CNAME to a separate challenge zone.
  - Left: get the certificates of many hosts from cert-manager's `kubernetes.io/tls` Secrets
    into the edge pods, without edge code.
    1. Confirm that cert-manager supports the production DNS provider (built in or webhook), set
       up the challenge zone and the `_acme-challenge` CNAMEs, and try `cnameStrategy: Follow`.
    2. Chart: a value such as `tls.hostSecrets: [{host, secretName}]` builds a projected volume,
       one `secret` source per host with `items` mapping `tls.key` to `<host>/privkey.pem` and
       `tls.crt` to `<host>/fullchain.pem`, the layout `ListenConfig.letsEncryptSsl` reads (a
       wildcard from the directory of its suffix). When set, the default config uses
       `listen.letsEncrypt` with the mount path as `letsEncryptPrefix`; otherwise the single
       `tls.existingSecret` as today. No `subPath`, kubelet does not update it, so a renewal
       arrives by kubelet's symlink swap and the file watcher reloads it, as item 3 verifies.
       The sources are not `optional` until item 18 is done: a missing Secret keeps the pod
       from starting.
    3. The operator creates the `Certificate`s and the `Issuer` with the DNS-01 solver, the chart
       does not (no cert-manager CRD dependency); an example in the chart README (item 15).
    4. Verify on kind, extending item 3's script: cert-manager with a self-signed CA
       `ClusterIssuer`, two `Certificate`s (one a wildcard), the chart with `tls.hostSecrets`;
       HTTPS serves both certificates, and after `cmctl renew` of one the new certificate
       without restart. The DNS-01 exchange is cert-manager's, checked once against Let's
       Encrypt staging with the production provider, not on kind.
- [ ] 13. IP database on the pods: production reads the IPinfo database (`ipLookup.ipInfoPath`).
  - P1.
  - An init container plus a native sidecar (`restartPolicy: Always`) download into a shared
    `emptyDir`, see option A of
    [ip-database-volume-draft.md](doc/design/ip-database-volume-draft.md). Standalone setups use
    a host timer that writes the same way.
  - Facts: IPinfo Lite `ipinfo_lite.mmdb` is 23.71 MB, updated daily, CC BY-SA 4.0, downloaded
    with an account token; a Secret or ConfigMap holds at most 1 MiB. The reader memory-maps the
    file, so the download goes to a temporary file in the same directory and is renamed into
    place, never written in place; `ConfigFileWatcher` already reloads on the rename.
  - Next:
    - a pinned downloader image, or a small script on a minimal image
    - the chart values block: enable, Secret name, URL, interval (daily); an HTTP validator
      (`If-None-Match`/`ETag` or `If-Modified-Since`) in the script, if IPinfo supports it
      (verify)
    - verify on kind that the edge's watcher sees a rename made by the sidecar in the shared
      `emptyDir` (inferred from inotify on a shared node directory, not tested; a rename in a
      local directory is picked up, `ConfigReloadTest.renamedIpDatabaseIsReloadedByTheWatcher`)
    - the operator documentation (item 15), with the host timer for standalone setups
- [ ] 14. draining with DNS spreading: external-dns with a node source publishes the labelled
  ingress nodes, TTL 60 s; a drain unlabels the node, waits the TTL and the sync interval, then
  drains.
  - P2: until then, drain at quiet times.
  - external-dns in the chart README (item 15) or as an example: node source, label filter, TTL,
    its own credentials; check how the version used treats a cordoned node.
  - Verify on kind that unlabelling a node removes its record (external-dns with an in-memory or
    test provider).
- [ ] 15. operator documentation for the direct node ingress: chart values, DNS, certificates,
  firewall, the restart and drain procedure, in the chart README
  - P1, with items 9 to 14.
- [ ] 16. port the two production configurations (shop production, staging and demo, see
  "Production configurations versus Gateway API" in
  [3-gap-analysis.md](doc/kubernetes-support/3-gap-analysis.md)) to the chart: `localhost:<port>`
  upstreams become Service names, the upstream still served by old infrastructure
  (`127.0.0.1:3080`) a host address on the private network; list what does not fit.
  - P1: shows early what the chart or the edge lacks.
  - Redirect of a bare host to `www.` (a `listen.hosts` entry next to a `www.` site): keep the
    path and the query, `301` for `GET`/`HEAD` and `308` for other methods, a README mention as a
    bug fix, see [www-redirect-draft.md](doc/design/www-redirect-draft.md). Today's answers are
    recorded by `CompleteTest.wwwRedirect*`; adjust them with the change, the README and the gap
    analysis row.
- [ ] 18. a missing certificate of one host fails the startup and rejects the whole reload:
  `SslSetup.build` loads a bundle for every known host with `listen.letsEncrypt`. Accept a known
  host whose files are missing: the default or fallback context answers it, a `WARN` per host and
  a gauge of the hosts without a certificate, a file that exists but is broken is still refused;
  then the chart's Secret sources of item 12 become `optional`. See "A known host without a
  certificate is accepted" in [direct-node-ingress.md](doc/design/direct-node-ingress.md).
  - P2: with DNS-01 the workaround is the order of the changes; required for HTTP-01, item 17
    in [NOT-YET.md](NOT-YET.md).

## Protection, admission

- [ ] Crawler detection from the Sensepitch Known Crawlers release: replace the embedded IP lists
  (removed) by the release zips read from a directory. Decisions and
  the operator-visible changes are in
  [known-crawlers-draft.md](doc/design/known-crawlers-draft.md).
  - P2: the embedded lists go stale between releases. Breaking change allowed.
  - Done: `ReleasedListsKnownCrawlerIpLookup` reads the zips and returns every matching list in
    order, checked against the fixture's `expectations.json`; the IP lookup keeps the most
    relevant one. The
    `Sp-Crawler-*` headers and `sensepitch.crawler.*` fields report it. `detectCrawler`
    (`admittedTierLevel`, `excludeTypes`) decides whether it bypasses, for requests with a
    User-Agent. See the README for migration. A zip
    added, removed or renamed into the directory reloads through `ConfigFileWatcher`, a rejected
    read counts in `sensepitch_known_crawlers_rejected_total`. The deflector counts the requests
    of crawler addresses in `sensepitch_crawler_requests_total`.
  - Open steps, each leaves the edge working:
    - [ ] delivery in the chart, the same mechanism as the IP database (item 13)
      - BLOCKED: needs the init container and sidecar downloader of Kubernetes item 13.
- [ ] restrict admissions per solved challenge; see the
  [replay draft](doc/design/admission-replay-draft.md) and
  [PoW admission design](doc/design/pow-admission.md)
  - P2 Security issue, stays here as a security issue until implemented. With Option A, replaying an answer on
    any node or site returns the same token, so replay no longer mints new admissions.
  - Next steps:
    - [ ] Freeze marker and token formats in the change that implements step 1 of the draft,
    with test vectors, recorded in
    [admission-replay-draft.md](doc/design/admission-replay-draft.md). The new scheme can be
    rolled out by adding a second token prefix to the configuration and bind it to the advanced
    scheme. Tokens don't need to carry difficulty or setup info in general. This can be derived
    from the prefix. The admission configuration would be shared with all services that
    accept it, anyways.
    - [ ] Implement or define steps, if needed

## Ingress, HTTP

- [ ] Slow clients and large requests, P2: implement in this order. Each step, its acceptance test
  and its compatibility note are an entry of the
  [implementation plan](doc/design/slow-client-protection-draft.md#implementation-plan).
  - Entry 1: count the plain HTTP listener's receive timeout with `ingress="plain_http"` instead
    of `nil_host`.
  - Entry 3: bound a slow upload, `receiveBodyTimeoutSeconds` on by default, 300 s.
  - Entry 7: refuse a body in `GET`, `HEAD` and `DELETE` with 400, outcome `completed`.
  - Entry 8: slow read, reproduced in `TimeoutsTest.slowReadIsNotBounded`: the idle send timeout
    counts the bytes taken from the outbound buffer as progress; no new bound.

- [ ] Close a connection in stages after an early answer, P2: every answer that ends the
  connection (408, the 400/414/431 of a bad head, `completeWithError`, the plain HTTP redirect,
  the 413 of `maxRequestBodyBytes`) closes the socket while the client may still be sending, so
  the client gets a reset (RFC 9112 section 9.6). Seen on 2026-11-29 on loopback: an 8 MB `POST`
  answered with 308 or 431 fails the client's write every time. Research, measurements and the
  decisions are in [lingering-close-draft.md](doc/design/lingering-close-draft.md): on by
  default, 2 s idle, 10 s total, 2 MiB. The `earlyAnswer...` tests in `PlainHttpListenerIT`
  record the reset; the next step turns them around.
  - One helper that closes in stages (`shutdownOutput`, reads and drops what follows with reads
    on, closes on the client's FIN or a bound), used by the answers to an incomplete request and
    the `closeAfterRequest` drain, with a unit test on a `DuplexChannel` test channel and the
    simulated clock; the bounds counted with phase `linger`.
  - The `listen.connection` keys, README (timeouts, shutdown, migration note) and the shutdown
    drain behaviour: a shutdown closes a lingering connection at once.

- [ ] QUIC support, HTTP/3 to the clients. Research, sources and decisions are in
  [quic-http3-draft.md](doc/design/quic-http3-draft.md) (2026-11-29, Netty 4.2.21.Final).
  - The [benchmark](performance-test/benchmark/README.md) can measure it: `shb` speaks HTTP/3.
  - Fits the rule that only encrypted traffic enters the request pipeline: QUIC always runs
    TLS 1.3, see [encrypted-transport.md](doc/design/encrypted-transport.md).
  - Opt-in with `listen.quic.enable`; on by default later, once it ran in production.
  - Steps, in this order; each fits one turn:
    1. A UDP listener with the QUIC handshake (`Http3.newQuicServerCodecBuilder`, a
       `QuicSslContext` with SNI, built eagerly in `SslSetup` from its bundles and replaced with
       them in one reload), answering a fixed response, a gauge of the pending handshakes and
       limits on them; an IT test with a minimal Netty QUIC/HTTP/3 client (`shb` otherwise).
    2. Run the request pipeline on a QUIC stream: a client address helper used by the five
       `remoteAddress() instanceof InetSocketAddress` places (migration supported: traits cached
       on the `QuicChannel`, refreshed when the IP of a validated path changes, captured per
       exchange), the TLS check from `QuicChannel.sslEngine()`, per-connection state on the
       `QuicChannel`, the timeouts per stream, GOAWAY on shutdown; tests through `Http3FrameToHttpObjectCodec`.
    3. `Alt-Svc: h3=":<advertisedPort>"; ma=86400` on every HTTPS response over TCP, the edge's
       own answers included, when QUIC is enabled.
       - BLOCKED: needs steps 1 and 2.
    4. `listen.quic` config keys (`enable`, `port`, `advertisedPort`, `maxConcurrentStreams`;
       the idle timeout from `listen.connection`), README (keys, metrics, the UDP port and
       firewall).
       - BLOCKED: needs step 1.
    5. Later, under resource pressure only: an adaptive Retry with a `QuicTokenHandler` of our
       own (Netty's only one is insecure), once the handshake gauge of step 1 shows the need.
       - BLOCKED: needs step 1 and production numbers.
    6. Chart: a UDP `containerPort` and `hostPort` 443 next to the TCP one (with Kubernetes item
       9), and the UDP firewall rule in the operator docs (item 15).
       - BLOCKED: nothing listens on UDP before step 1.
    7. Benchmark: run it twice, with HTTP/1.1 and with QUIC.
       - BLOCKED: needs steps 1 and 2.

- [ ] Headers sent to the upstream: one header per property as today, switchable per group
  (`upstreamHeaders.location`, `.crawler`, `.admission`), all on by default; see
  [upstream-headers-draft.md](doc/design/upstream-headers-draft.md).
  - P3.
  - The config keys in a record with a `DEFAULT`, a reload test that a switched-off group is no
    longer sent while the request log keeps its fields.
  - README: the header table with the groups.

## Evergreen / Cleanups

- [ ] Review this file and CI regularly: suggest removals or a lower priority for entries without
  a visible effect for the operator, move optional work to [NOT-YET.md](NOT-YET.md), and check the
  GitHub CI actions; add an entry or fix right away if something is broken
- [ ] Improve code according to rules; Ongoing review principle; record concrete inconsistencies as separate tasks.
- [ ] improve code coverage towards 100%, prioritize uncovered risk and meaningful behavior rather than a percentage alone.
- [ ] Check and fix that no unit tests waits in real time, replace with a simulated clock, see [doc/design/test-speed.md](doc/design/test-speed.md)
