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
  - The flaky test summary also lists the covered lines and branches of every run. If they
    differ between runs, a test path depends on timing: compare the `jacoco.csv` of the runs in
    the artifact to find the class, and add a test that covers the missed part
    deterministically (see the `ConfigFileWatcher` case in `doc/design/test-speed.md`). The
    floor's gap of 3 lines and branches hides such a variation from the gate.
  - Act only on what the workflows reported on the recent run; a failure seen once in a local
    or agent build is not added here. The general remedies are in
    [test-speed.md](doc/design/test-speed.md).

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
    `portmap` keeps the client address.
  - The plain HTTP redirect uses `listen.redirectHttpsPort` (the chart sets 443), not the
    container port 17443; the chart has no `httpPort` yet, item 9 adds it with `hostPort` 80.
- [ ] 12. certificates on Kubernetes, today an ACME client on the host writes the Let's Encrypt
  directory `listen.letsEncrypt` reads.
  - P1.
  - cert-manager with DNS-01, `_acme-challenge` delegated by CNAME to a separate challenge zone.
  - Left: get the certificates of many hosts from cert-manager's `kubernetes.io/tls` Secrets
    into the edge pods, without edge code. The production DNS provider and the challenge zone are
    in [OPEN.md](OPEN.md).
    1. Chart: a value such as `tls.hostSecrets: [{host, secretName}]` builds a projected volume,
       one `secret` source per host with `items` mapping `tls.key` to `<host>/privkey.pem` and
       `tls.crt` to `<host>/fullchain.pem`, the layout `ListenConfig.letsEncryptSsl` reads (a
       wildcard from the directory of its suffix). When set, the default config uses
       `listen.letsEncrypt` with the mount path as `letsEncryptPrefix`; otherwise the single
       `tls.existingSecret` as today. No `subPath`, kubelet does not update it, so a renewal
       arrives by kubelet's symlink swap and the file watcher reloads it, as the kind deployment
       test verifies for `tls.existingSecret`.
       The sources may now be `optional`: the edge starts without a host's files, that host
       gets the default certificate and is counted in `sensepitch_tls_hosts_without_certificate`.
    2. The operator creates the `Certificate`s and the `Issuer` with the DNS-01 solver, the chart
       does not (no cert-manager CRD dependency); an example in the chart README (item 15).
    3. Verify on kind, extending `charts/kind-deployment-test.sh`: cert-manager with a
       self-signed CA `ClusterIssuer`, two `Certificate`s (one a wildcard), the chart with
       `tls.hostSecrets`; HTTPS serves both certificates, and after `cmctl renew` of one the new
       certificate without restart. The DNS-01 exchange is cert-manager's and is not tested on
       kind, see [OPEN.md](OPEN.md).
- [ ] 13. IP database on the pods: production reads the IPinfo database (`ipLookup.ipInfo.path`).
  - P1.
  - The edge downloads the database itself into a scratch directory (decided 2026-12-01, no
    sidecar), see
    [common-scratchdir-and-automatic-refresh.md](doc/design/common-scratchdir-and-automatic-refresh.md).
  - The downloads are built (13a, 13b), the decisions and proposals are in the design document.
    Open:
    - [ ] 13c. the chart mounts an `emptyDir` as `process.scratchDirectory` and takes the IPinfo token
      from a Secret; the kind deployment test checks that the edge downloads the crawler release
      through the pod's egress. The operator documentation is item 15.
- [ ] 14. draining with DNS spreading: external-dns with a node source publishes the labelled
  ingress nodes, TTL 60 s; a drain unlabels the node, waits the TTL and the sync interval, then
  drains.
  - P2: until then, drain at quiet times.
  - external-dns in the chart README (item 15): node source, label filter, TTL, its own
    credentials. How it treats a cordoned node is in [OPEN.md](OPEN.md).
  - Verify on kind that unlabelling a node removes its record (external-dns with an in-memory or
    test provider).
- [ ] 15. operator documentation for the direct node ingress: chart values, DNS, certificates,
  firewall (the node must let 80 and 443 through), the restart and drain procedure, in the chart
  README
  - P1, with items 9 to 14.
- [ ] 16. find what the chart or the edge lacks for the two production configurations (shop
  production, staging and demo, see "Production configurations versus Gateway API" in
  [3-gap-analysis.md](doc/kubernetes-support/3-gap-analysis.md)): `localhost:<port>` upstreams
  become Service names, the upstream still served by old infrastructure (`127.0.0.1:3080`) a host
  address on the private network. Record what does not fit in the gap analysis and add an entry
  here per gap; the ported values live in the deployment repository, see [OPEN.md](OPEN.md).
  - P1: shows early what the chart or the edge lacks.

## Protection, admission

- [ ] P3 Verify a `User-Agent` match by forward-confirmed reverse DNS, the `reverse_dns` of its
  entry, so a forged `User-Agent` does not pass; the lookup must not block the event loop. Entries
  with it: `yandex/yandexbot`, `yandex/yandexmobilebot`, `pinterest/pinterestbot`,
  `baidu/baiduspider`, `seznam/seznambot`, `sansec/security-monitor`, `majestic/ort`;
  `huawei/petalbot` once its suffixes are known. See
  [crawler-detection.md](doc/design/crawler-detection.md).
  - First a design section in `crawler-detection.md`: the resolver, the cache of results, what
    the admission does while a lookup is pending, and the outcome of a failed or timed out
    lookup.
- [ ] P3 Verify Web Bot Auth (HTTP message signatures, RFC 9421) against the key directory of the
  `web_bot_auth` origin of an entry, so a forged `User-Agent` does not pass. Entries with it:
  `exa/exasearchbot`, `shopify/cloudsurf`, `cloudflare/browser-rendering-crawler`. See
  [crawler-detection.md](doc/design/crawler-detection.md). Bots recognized only by their
  signature, without a `User-Agent` to match, are in [OPEN.md](OPEN.md).
  - First a design section in `crawler-detection.md`: fetching and caching the key directory,
    what the admission does while it is fetched, and the outcome of a failed fetch or
    verification.

## Evergreen / Cleanups

- [ ] Review this file and CI regularly: suggest removals or a lower priority for entries without
  a visible effect for the operator, move optional work to [NOT-YET.md](NOT-YET.md), move things 
  that require decisions or work not within this repository to [OPEN.md](OPEN.md), and check the
  GitHub CI actions; add an entry or fix right away if something is broken
- [ ] Review the uncovered lines and branches in `target/site/jacoco/jacoco.csv` by risk (request
  handling, validation, cleanup before the rest) and add an entry per gap worth closing, rather
  than chasing a percentage.
