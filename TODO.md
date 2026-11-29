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
needs; P2 = robustness; P3 = the rest. Notes record decisions to make before implementation.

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
done or merged. Items after item 3 build on its deployment check on a local kind cluster.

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
  - Decided: `hostPort` 80/443 to container ports 17080/17443. The pod stays non-root in its own
    network namespace; the CNI `portmap` plugin forwards with DNAT, which keeps the client address
    (verify with the chosen CNI, first on kind, whose default CNI supports `portmap`). Cilium
    serves host ports only with its host port support enabled; list such CNI prerequisites in the
    chart README (item 15). Not chosen: `hostNetwork: true`, ports below 1024 as non-root would
    need file capabilities on `java` or the node's `ip_unprivileged_port_start` (inferred, not
    verified); `1-architecture.md` assumes the capability is enough.
  - Decided: a restart refuses connections on the node in between, the scheduler allows one pod
    per host port and node (`maxSurge: 0`); browsers try the next address of the name. Check the
    clients that matter, e.g. payment provider webhooks, which may not retry. The overlap with
    `SO_REUSEPORT` is parked in [NOT-YET.md](NOT-YET.md) under "Configuration, operations".
  - The node firewall must let 80 and 443 through.
- [ ] 12. certificates on Kubernetes, today an ACME client on the host writes the Let's Encrypt
  directory `listen.letsEncrypt` reads.
  - P1.
  - Decided (2026-11-29): cert-manager with DNS-01. The edge needs no code for it, wildcards
    become possible, and none of the HTTP-01 problems of the research below arise. A DNS
    provider with an API is needed anyway for external-dns in the Gateway API plan; the write
    access of the credentials can be narrowed by a CNAME of `_acme-challenge.<host>` to a
    separate zone or acme-dns. Not chosen: an ACME client in the edge (account and keys shared
    by all nodes).
  - Parked: HTTP-01, see "ACME HTTP-01 on the HTTP listener" in [NOT-YET.md](NOT-YET.md). The
    research (2026-11-28, cert-manager 1.21.3 and comparable products) is in
    [acme-http01-route-draft.md](doc/design/acme-http01-route-draft.md): a fixed route to "the
    solver" does not work, cert-manager starts one solver pod per challenge.
  - Left: get the certificates of many hosts from cert-manager's `kubernetes.io/tls` Secrets
    into the edge pods, without edge code.
    1. Confirm that cert-manager supports the production DNS provider (built in or webhook) and
       decide on the CNAME delegation of `_acme-challenge`.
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
  - Decided: option A of
    [ip-database-volume-draft.md](doc/design/ip-database-volume-draft.md), an init container
    plus a native sidecar (`restartPolicy: Always`) in the chart that download into a shared
    `emptyDir`, each to a temporary file in that directory renamed into place. The edge mounts the
    volume `readOnly: true` and points `ipLookup.ipInfoPath` at it; the token is a small Secret
    mounted only into the two downloader containers. Why: the token and the egress to ipinfo.io
    stay out of the public-facing process, the edge needs no download code, and the existing
    watcher reloads on the rename. Against: every pod downloads 24 MB per update and its sidecar
    needs egress; a pod cannot start while IPinfo is unreachable. Standalone setups use a host
    timer that writes the same way.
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
      `emptyDir` (inferred from inotify on a shared node directory, not tested)
    - a test that a renamed database is picked up without a `reload` call
    - the operator documentation (item 15), with the host timer for standalone setups
- [ ] 14. draining with DNS spreading: a node's address stays in client caches for the DNS TTL
  after it is removed from DNS. Decide who maintains the records without the controller (by hand
  or external-dns with a node source), the TTL, and the order for
  a node drain or upgrade: remove from DNS, wait the TTL, then drain.
  `terminationGracePeriodSeconds` cannot cover a TTL of minutes.
  - P2: until then, drain at quiet times.
- [ ] 15. operator documentation for the direct node ingress: chart values, DNS, certificates,
  firewall, the restart and drain procedure, in the chart README
  - P1, with items 9 to 14.
- [ ] 16. port the two production configurations (shop production, staging and demo, see
  "Production configurations versus Gateway API" in
  [3-gap-analysis.md](doc/kubernetes-support/3-gap-analysis.md)) to the chart: `localhost:<port>`
  upstreams become Service names, the upstream still served by old infrastructure
  (`127.0.0.1:3080`) a host address on the private network; list what does not fit.
  - P1: shows early what the chart or the edge lacks.
- [ ] 18. a missing certificate of one host fails the startup and rejects the whole reload:
  `SslSetup.build` loads a bundle for every known host with `listen.letsEncrypt`. So a new host
  can only be added after cert-manager has written its Secret, and the reload carries no other
  change until then. Decide whether a known host without a certificate is accepted (HTTPS for
  it falls back, picked up when the files appear); then the chart's Secret sources of item 12
  can be `optional`.
  - P2: with DNS-01 the workaround is the order of the changes; required for HTTP-01, item 17
    in [NOT-YET.md](NOT-YET.md).

## Protection, admission

- [ ] Crawler detection from the Sensepitch Known Crawlers release: replace the embedded IP lists
  (removed) by the release zips read from a directory. Decisions and
  the operator-visible changes are in
  [known-crawlers-draft.md](doc/design/known-crawlers-draft.md).
  - P2: the embedded lists go stale between releases. Breaking change allowed.
  - Done: `KnownCrawlerLists` reads the zips and returns every matching feed in order, checked
    against the fixture's `expectations.json`. `ipLookup.knownCrawlers` (directory,
    `admittedTierLevel`, `excludeTypes`) names the crawler of an address by the first admitted
    feed in the existing `crawler` trait; a missing or empty directory or a broken zip refuses
    the start; unset, no address is a crawler, with a `WARNING` (the embedded lists and their
    `update.sh` are removed, migration note in the README). `DetectCrawler` checks the
    address before the User-Agent (`crawler-ip-match` when both match); the best match that is
    not admitted (tier level, excluded tags) is reported as the `crawler-not-admitted` trait
    without a bypass; full-pipeline scenarios from the fixture in `KnownCrawlersBDDTest`. A zip
    added, removed or renamed into the directory reloads through `ConfigFileWatcher`, a rejected
    read counts in `sensepitch_known_crawlers_rejected_total`.
  - Open steps, each leaves the edge working:
    - [ ] the list of matches in `IpTraits`, the request log and the headers, replacing the
      `crawler` and `crawler-not-admitted` traits; README sections and a migration note
    - [ ] `sensepitch_crawler_requests_total{ingress,vendor,tier,tag,admitted}`, after recording
      the number of vendors, tiers and tags of the current release
    - [ ] Double check against code anitpatterns and IP lookup is done only once per connection 
      in the crawler database and in the maxmind database
    - [ ] delivery in the chart, the same mechanism as the IP database (item 13)
      - BLOCKED: needs the init container and sidecar downloader of Kubernetes item 13.
- [ ] restrict admissions per solved challenge; see the
  [replay draft](doc/design/admission-replay-draft.md) and
  [PoW admission design](doc/design/pow-admission.md)
  - P2 Security issue, stays here as a security issue until implemented. With Option A, replaying an answer on
    any node or site returns the same token, so replay no longer mints new admissions.
  - Next steps:
    - [ ] Freeze marker and token formats. The new scheme can be rolled out by
    adding a second token prefix to the configuration and bind it to the advanced scheme.
    Tokens don't need to carry difficulty or setup info in general. This can be derived
    from the prefix. The admission configuration would be shared with all services that
    accept it, anyways.
    - [ ] Implement or define steps, if needed

## Ingress, HTTP

- [ ] Slow and large requests: implement the entries below in order. Research, sources and the
  [implementation plan](doc/design/slow-request-protection-draft.md#implementation-plan), with the
  acceptance test, the compatibility notes and what lands together per entry, are in
  [slow-request-protection-draft.md](doc/design/slow-request-protection-draft.md) and
  [request-body-limit-draft.md](doc/design/request-body-limit-draft.md).
  - P2. Today (read and measured 2026-11-20 to 2026-11-28): no body limit, the body streams with
    backpressure (64 KiB water mark); the header (`maxHeaderSize`, 8192 bytes) and request line
    (`maxInitialLineLength`, 4096) limits are answered 431 and 414 by `DecoderFailureHandler`,
    outcome `request_too_large`. The head and the keep-alive wait share one total of
    `readTimeoutSeconds` (30 s), which is also the idle body timeout. `requestTimeoutSeconds`
    (total body time, phase `request_total`) is `0`, off. The plain HTTP listener has no receive
    timer at all (read from the code).
  - The draft needs to be simplified, previous decisions cost too much performance overhead.
    We need to ensure robust operation, with minimal overhead and additional setup options.
    - [ ] remove `requestHeadTimeoutSeconds`, one tight timer for the next request header is enough
    - [ ] make sure timers are efficient and there is only one timer running per request, representing
      the nearest event

- [ ] QUIC support, HTTP/3 to the clients
  - The [benchmark](performance-test/benchmark/README.md) can measure it: `shb` speaks HTTP/3.
  - Fits the rule that only encrypted traffic enters the request pipeline: QUIC always runs
    TLS 1.3, see [encrypted-transport.md](doc/design/encrypted-transport.md).
  - enabled by default, listener gets quic.disable. QuickConfig just has disable for now, maybe we need more protocol options (ideas?)
  - Do some IT tests with a minimal Netty client, if that is possible, shb otherwise
  - Add QUIC to the benchmarks, meaning benchmark needs to run twice the time with HTTP1.1 and QUIC

## Evergreen / Cleanups

- [ ] Review this file and CI regularly: suggest removals or a lower priority for entries without
  a visible effect for the operator, move optional work to [NOT-YET.md](NOT-YET.md), and check the
  GitHub CI actions; add an entry or fix right away if something is broken
- [ ] Improve code according to rules; Ongoing review principle; record concrete inconsistencies as separate tasks.
- [ ] improve code coverage towards 100%, prioritize uncovered risk and meaningful behavior rather than a percentage alone.
- [ ] Check and fix that no unit tests waits in real time, replace with a simulated clock, see [doc/design/test-speed.md](doc/design/test-speed.md)
