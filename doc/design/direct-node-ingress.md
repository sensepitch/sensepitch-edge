# Direct node ingress on Kubernetes

This document records the decisions for running the standalone edge as the ingress of a
Kubernetes cluster, terminating TLS directly on the nodes without a provider load balancer: the
items 9 and 12 to 18 of "Kubernetes, direct node ingress" in [`TODO.md`](../../TODO.md). The
chart is [charts/sensepitch-edge](../../charts/sensepitch-edge/README.md); the certificate
loading is in [`SslSetup`](../../src/main/java/org/sensepitch/edge/SslSetup.java). The Gateway
API controller, which would take over parts of this, is parked in
[NOT-YET.md](../../NOT-YET.md); its architecture is in
[1-architecture.md](../kubernetes-support/1-architecture.md).

## Purpose and scope

Cloud hosts with their own public IPv4 and IPv6 addresses, no NAT and no load balancer in front.
The edge runs as a DaemonSet on labelled ingress nodes, takes ports 80 and 443 on the node
addresses, and DNS lists the node addresses (DNS spreading). The TCP peer stays the client, so
`bypass.remotes` and the IP traits work without PROXY protocol. Bounds: the edge stays a
non-root process, and the edge gets no code that only Kubernetes needs where the cluster has a
component for it.

## Design decisions

### `hostPort` 80 and 443 to the container ports 17080 and 17443

Decided before 2026-11-29 (item 9). The pod stays non-root in its own network namespace; the CNI
`portmap` plugin forwards with DNAT, which keeps the client address. Verified on 2026-12-14 on
kind v0.33.0 with Kubernetes 1.37.0 and kind's default CNI, which supports `portmap`:
[charts/kind-deployment-test.sh](../../charts/kind-deployment-test.sh) finds in the request log
the address the client container reports for its own socket. Other CNIs are not verified. Cilium
serves host ports only with its host port support enabled; the chart README lists such CNI
prerequisites (item 15). The plain HTTP redirect uses `listen.redirectHttpsPort`, which the chart
sets to 443, not the container port.

Not chosen: `hostNetwork: true`, because ports below 1024 as non-root would need file
capabilities on `java` or the node's `ip_unprivileged_port_start` (inferred, not verified);
`1-architecture.md` assumes the capability is enough.

### A restart refuses connections on its node

Decided before 2026-11-29 (item 9). The scheduler allows one pod per host port and node, so the
update strategy is `maxSurge: 0`: while a node's pod restarts, its address refuses connections,
and browsers try the next address of the name. To check: the clients that matter, e.g. payment
provider webhooks, which may not retry. The overlap with `SO_REUSEPORT` is parked in
[NOT-YET.md](../../NOT-YET.md) under "Configuration, operations".

### Certificates by cert-manager with DNS-01

Decided on 2026-11-29 (item 12). The edge needs no code for it, wildcards become possible, and
none of the HTTP-01 problems arise (concurrent solver pods, a CA network path to a particular
node, the self check through the node addresses), see option F of
[acme-http01-route-draft.md](acme-http01-route-draft.md). A DNS provider with an API is needed
for the node records anyway (below). Not chosen: an ACME client in the edge, whose account and
keys all nodes would share; HTTP-01, parked as item 17 in [NOT-YET.md](../../NOT-YET.md).

The certificates reach the pods as cert-manager's `kubernetes.io/tls` Secrets, mounted in the
Let's Encrypt directory layout that `listen.letsEncrypt` reads; the steps are in `TODO.md`,
item 12.

### `_acme-challenge` is delegated by CNAME to a separate zone

Decided by the maintainer on 2026-11-30 (item 12). `_acme-challenge.<host>` is a CNAME to a
record in a zone used only for challenges, and cert-manager's credentials can write only that
zone. A leaked cert-manager credential then cannot change the site records. The cost: one CNAME
per host (or per wildcard), created once with the host, and a DNS-01 solver configured for the
challenge zone; cert-manager follows the CNAME with `cnameStrategy: Follow` on the solver (from
its documentation, not tried here). The production DNS provider must be supported by cert-manager,
built in or by a webhook, still to confirm.

Not chosen: one token scoped to the main zone, as external-dns has (simpler, but cert-manager
could then rewrite every record); a self-hosted acme-dns (one more service to run).

### The edge downloads the IP database itself

Decided by the maintainer on 2026-12-01 (item 13): the edge downloads the database, and the
crawler release, into a scratch directory, an `emptyDir` on the pod, see
[common-scratchdir-and-automatic-refresh.md](common-scratchdir-and-automatic-refresh.md). It
replaces option A of [ip-database-volume-draft.md](ip-database-volume-draft.md), decided before
2026-11-29: an init container and a native sidecar downloading into a shared `emptyDir`.

### external-dns with a node source publishes the node addresses, TTL 60 s

Decided by the maintainer on 2026-11-30 (item 14). Without the Gateway API controller nothing
writes `status.addresses`, so external-dns reads the nodes themselves: its node source, filtered
to the labelled ingress nodes, publishes their external addresses for the served names. Removing
the label takes a node out of DNS; whether a cordoned node is dropped as well depends on
external-dns's handling of unschedulable nodes in the version used (not checked). The record TTL
is 60 s, so the wait before a drain stays short; more DNS queries reach the provider than with a
longer TTL.

The order for a node drain or upgrade: remove the node from DNS (unlabel it), wait the TTL plus
the external-dns sync interval, then drain. `terminationGracePeriodSeconds` cannot cover the wait,
it is part of the procedure in the operator documentation (item 15). external-dns uses its own
credentials for the main zone, separate from cert-manager's (above).

Not chosen: records maintained by hand with a TTL of 300 s, no extra component, but every drain
needs a manual DNS edit and a five minute wait.

### A known host without a certificate is accepted

Decided by the maintainer on 2026-11-30 (item 18). Today `SslSetup.build` loads a bundle for every
known host with `listen.letsEncrypt`, so one missing certificate fails the startup and rejects the
whole reload; a new host can only be added after cert-manager has written its Secret. With the
change, a host whose files are missing gets no bundle: a TLS handshake for it is answered with the
default or fallback context, so the client sees a certificate error for that host only, until the
files appear and the watcher reloads. The startup and the reload log a `WARN` line per such host,
and a gauge counts the known hosts without a certificate, so the state is visible and alertable.
A file that exists but cannot be read or parsed is still refused, as today: only absence is
accepted. The chart's Secret sources (item 12) then become `optional`.

Not chosen: refusing as today, which keeps the order of changes as the only workaround and
blocks HTTP-01 (item 17 in [NOT-YET.md](../../NOT-YET.md)).

Implemented on 2026-11-30 in [`SslSetup`](../../src/main/java/org/sensepitch/edge/SslSetup.java):
only a missing file (`NoSuchFileException`) of a Let's Encrypt host is accepted; the missing file
stays recorded in the build's files, so the watcher reloads when it appears. An SNI entry for the
host still gives it its certificate. The gauge is `sensepitch_tls_hosts_without_certificate`,
without labels; the warning names host and file. Without `listen.ssl`, the default is the first
loaded host's certificate, and with no certificate at all the setup is still refused. The
description above is the state before.

## Limitations

- Only the single-node part has run: the kind deployment test
  ([charts/kind-deployment-test.sh](../../charts/kind-deployment-test.sh)) checks the DaemonSet's
  redirect, HTTPS and client address on one labelled node. DNS spreading over several nodes and a
  CNI other than kind's have not run.
- DNS spreading has no health check: a failed node stays in DNS until it is unlabelled or
  external-dns drops it, and clients keep it for the TTL.
- The external-dns node source and cert-manager's `cnameStrategy` are taken from their
  documentation, not tried.

## Planned improvements

The steps are in `TODO.md`, "Kubernetes, direct node ingress".
