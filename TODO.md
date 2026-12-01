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

The numbers are kept from the earlier plan, other documents refer to them; missing numbers are done
or merged. The items build on the deployment test of the standalone chart on a kind cluster,
[charts/kind-deployment-test.sh](charts/kind-deployment-test.sh), which the `test-chart` job of
[ci.yml](.github/workflows/ci.yml) runs on every push and pull request. The decisions of the items
are in [direct-node-ingress.md](doc/design/direct-node-ingress.md).

- [ ] 9. node ingress mode in the chart: DaemonSet on labelled ingress nodes, ports 80 and 443 on
  the node addresses.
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
       arrives by kubelet's symlink swap and the file watcher reloads it, as the kind deployment
       test verifies for `tls.existingSecret`.
       The sources may now be `optional`: the edge starts without a host's files, that host
       gets the default certificate and is counted in `sensepitch_tls_hosts_without_certificate`.
    3. The operator creates the `Certificate`s and the `Issuer` with the DNS-01 solver, the chart
       does not (no cert-manager CRD dependency); an example in the chart README (item 15).
    4. Verify on kind, extending `charts/kind-deployment-test.sh`: cert-manager with a
       self-signed CA `ClusterIssuer`, two `Certificate`s (one a wildcard), the chart with
       `tls.hostSecrets`; HTTPS serves both certificates, and after `cmctl renew` of one the new
       certificate without restart. The DNS-01 exchange is cert-manager's, checked once against
       Let's Encrypt staging with the production provider, not on kind.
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

## Ingress, HTTP

- [ ] QUIC support, HTTP/3 to the clients, the rest. Built on 2026-12-01 (opt-in with
  `listen.quic.enable`), design and decisions in [quic-http3.md](doc/design/quic-http3.md).
  - An adaptive Retry under resource pressure only, with a `QuicTokenHandler` of our own (Netty's
    only one is insecure), once `sensepitch_quic_handshakes_pending` and
    `sensepitch_quic_handshakes_total{outcome="rejected_limit"}` show the need.
    - BLOCKED: needs production numbers.
  - Chart: a UDP `containerPort` and `hostPort` 443 next to the TCP one (with Kubernetes item
    9), `listen.quic.advertisedPort` 443, and the UDP firewall rule in the operator docs (item 15).
  - Report to Netty: `SockaddrIn.setIPv4` writes the port in native byte order, so quiche's path
    events carry it swapped on little-endian machines, see "Netty reports the port of a path
    event with swapped bytes" in the design document. Remove the workaround in
    `QuicConnectionHandler#reportedPeer` once a release fixes it.
  - On by default, once it ran in production.
  - Performance, see [quic-performance.md](doc/design/quic-performance.md) "Planned
    improvements": a lighter pipeline per QUIC stream; the request built directly from the
    `Http3Headers`; Netty's leak detection off in production, on in the tests; a benchmark run of
    all three proxies on a quiet machine.

## Evergreen / Cleanups

- [ ] Review this file and CI regularly: suggest removals or a lower priority for entries without
  a visible effect for the operator, move optional work to [NOT-YET.md](NOT-YET.md), and check the
  GitHub CI actions; add an entry or fix right away if something is broken
- [ ] Improve code according to rules; Ongoing review principle; record concrete inconsistencies as separate tasks.
- [ ] improve code coverage towards 100%, prioritize uncovered risk and meaningful behavior rather than a percentage alone.
- [ ] Check and fix that no unit tests waits in real time, replace with a simulated clock, see [doc/design/test-speed.md](doc/design/test-speed.md)
