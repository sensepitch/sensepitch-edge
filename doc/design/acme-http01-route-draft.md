# ACME HTTP-01 on the plain HTTP listener (draft)

**Draft, parked.** On 2026-11-29 item 12 chose cert-manager with DNS-01, see option F;
HTTP-01 is item 17 in [NOT-YET.md](../../NOT-YET.md), see "With the Gateway API controller"
below. This is the research for `TODO.md` item 12 of "Kubernetes, direct
node ingress", "certificates on Kubernetes". The item decided cert-manager with HTTP-01 and
named as the next step "a fixed route for `/.well-known/acme-challenge/` to the solver on the
plain HTTP listener". This draft checks that premise against how cert-manager publishes its
solver, and compares the ways a standalone edge, without the Gateway API controller parked in
[NOT-YET.md](../../NOT-YET.md), can answer the challenge. The open choices are unchecked boxes
for the maintainer.

The code statements for Sensepitch Edge were checked against `main` at `afabfad` on 2026-11-28.
The web and GitHub sources were read on 2026-11-28; cert-manager source is quoted from tag
`v1.21.3` (released 2026-10-23, commit `925c2228`). Versions, tags and dates for the comparable
products are listed in each subsection below.

## Summary

- A fixed route to "the solver" does not exist in cert-manager's model: every challenge gets
  its own solver pod and Service with a generated name, and a pod answers only its own token
  and domain, every other incoming request with 404. One certificate with two names already has
  two challenges, so two pods, at the same time.
- A Service with a fixed name that selects all solver pods by their common label works only
  while exactly one challenge of the namespace is pending. Everything else needs either a list
  of the solver endpoints (a Kubernetes API watch or a headless Service tried pod by pod) or no
  solver at all.
- No solver at all is possible: the HTTP-01 answer is `token.thumbprint`, where the thumbprint
  is a hash of the ACME account's public key (RFC 8555, section 8.1). An edge that knows the
  thumbprint answers every challenge itself, on every node, without forwarding plaintext
  anywhere. acme.sh calls this "stateless mode", and Caddy's CertMagic falls back to the same
  blind reply when distributed solving is disabled; HAProxy 3.2's native ACME client is *not*
  stateless (it populates a process-local per-token virtual map). A stateless responder can
  return only one thumbprint per host because the HTTP-01 request carries only the token. This
  fits the port-80 pipeline best, see [encrypted-transport.md](encrypted-transport.md), "Port 80
  is a separate pipeline".

## Facts

### What the CA requires

- RFC 8555, section 8.1: "keyAuthorization = token || '.' || base64url(Thumbprint(accountKey))";
  section 8.3: "This request MUST be sent to TCP port 80 on the HTTP server.", "Verify that the
  body of the response is a well-formed key authorization.", "The server SHOULD follow
  redirects when dereferencing the URL."
- Let's Encrypt, [challenge types](https://letsencrypt.org/docs/challenge-types/) (last updated
  2026-02-12): "Our implementation of the HTTP-01 challenge follows redirects, up to 10
  redirects deep.", "It only accepts redirects to “http:” or “https:”, and only to ports 80 or
  443.", "When redirected to an HTTPS URL, it does not validate certificates", "This challenge
  cannot be used to issue wildcard certificates.", "If you have multiple web servers, you have to
  make sure the file is available on all of them."
- Let's Encrypt validates from several network paths:
  [multi-perspective validation](https://letsencrypt.org/2020/02/19/multi-perspective-validation/)
  (2020-02-19) names "the primary path from our data center, and at least two of the three remote
  paths". With DNS spreading (item 9) the paths may resolve to different nodes, so every edge
  node must answer every pending challenge.

### How cert-manager publishes the solver

From the [HTTP01 documentation](https://cert-manager.io/docs/configuration/acme/http01/) (version
"latest", release 1.21) and the source at `v1.21.3` (2026-10-23):

- Per challenge, cert-manager creates a solver pod (`pkg/issuer/acme/http/pod.go`,
  `GenerateName: "cm-acme-http-solver-"`) started with `--listen-port=8089`, `--domain`,
  `--token` and `--key` of that challenge, and a Service with the same `GenerateName`
  (`service.go`), port `8089`, `Selector: podLabels`, type `NodePort` unless `serviceType` is
  set: "By default, type `NodePort` will be used when you don't set HTTP01 or when you set
  `serviceType` to an empty string."
- The pod labels (`podLabels`, constants in `pkg/apis/acme/v1/types.go`):
  `acme.cert-manager.io/http-domain` and `acme.cert-manager.io/http-token`, each an Adler-32
  checksum of the domain and the token, and `acme.cert-manager.io/http01-solver: "true"`.
  `ensurePod` finds the pod of a challenge by these labels plus the owner reference, at most
  one pod per challenge. The pods live in the namespace of the challenge, i.e. of the
  Certificate.
- `podTemplate`: "The added labels and annotations will merge on top of the cert-manager
  defaults, overriding entries with the same key." "No other spec fields can be edited."
- The solver (`pkg/issuer/acme/http/solver/solver.go`) answers `/` and `/healthz` with 200,
  and otherwise 404 unless the directory of the path is the challenge path, the `Host` without
  port equals `--domain` and the last path segment equals `--token`; then 200, `Cache-Control:
  no-cache, no-store, must-revalidate` and the body `--key`. So a pod answers 404 for the token
  of another challenge.
- Publishing: with `ingressClassName` (or the legacy `class`) "cert-manager will create new
  `Ingress` resources" per challenge, `GenerateName: "cm-acme-http-solver-"`, a rule for the
  domain with the path `/.well-known/acme-challenge/<token>` (`PathTypeExact` behind the feature
  gate `ACMEHTTP01IngressPathTypeExact`, else `ImplementationSpecific`) to the solver Service on
  port 8089 (`ingress.go`). With `name`, "cert-manager will edit the named ingress resource in
  order to solve HTTP01 challenges", prepending that path to the rule of the domain. With
  `gatewayHTTPRoute` (`httproute.go`), cert-manager creates a temporary `HTTPRoute`
  (`GenerateName: "cm-acme-http-solver-"`) with `PathMatchExact` on
  `/.well-known/acme-challenge/<token>` to the solver Service on port 8089.
- Self check before it asks the CA to validate (`pkg/issuer/acme/http/http.go`, `pod.go`,
  `ingress.go`): `Present` requires either `ingress` or `gatewayHTTPRoute` and creates the
  solver Pod, Service, and Ingress or `HTTPRoute`, returning immediately without waiting for Pod
  readiness or Ingress status. `Check` then runs `testReachability` against
  `http://<domain>/.well-known/acme-challenge/<token>` from the cert-manager pod,
  `requiredPasses: 5` (2 s apart), each expecting status `200` and exact body equality with
  `ch.Spec.Key`; it sets no `CheckRedirect`, so redirects are followed (with
  `InsecureSkipVerify: true`), with the comment "The ACME spec says that a verifier should try
  on http port 80 first, but to follow any redirects which may be returned." The request goes
  through the public DNS name, so the cluster must reach its own node addresses on port 80
  (inferred, not tested on kind).
- The challenge key: `pkg/controller/acmeorders/util.go` calls
  `cl.HTTP01ChallengeResponse(ch.Spec.Token)`, which in `third_party/forked/acme/acme.go`
  (`keyAuth`, line 748) returns `fmt.Sprintf("%s.%s", token, th)` — token first, matching
  RFC 8555 section 8.1. The doc comment of `ChallengeSpec.Key` (`types_challenge.go`) states the
  reverse order (`<thumbprint>.<token>`) and is wrong.
- The account key: "Secret resource that will be used to store the account's private key"
  (`privateKeySecretRef`, [ACME issuer](https://cert-manager.io/docs/configuration/acme/));
  "If the `disableAccountKeyGeneration` field is set, cert-manager will not create a new ACME
  account and use the existing key specified in `privateKeySecretRef`"; "You may want to reuse
  a single ACME account across multiple clusters."

### Comparable products

Summary across the four comparison dimensions (sources and versions in the subsections below):

| Product | Answer | Multi-node | Concurrent | Self check |
| --- | --- | --- | --- | --- |
| ingress-nginx | solver | API watch + NGINX reload | 1 `location`/token | Port 80 (exempt) |
| Traefik + cm | solver | API watch, in-memory | 1 router/token | Port 80 (`allowACMEByPass`) |
| Traefik ACME | own (`lego`) | Single instance (OSS) | `[token][domain]` map | N/A |
| Caddy (CertMagic) | own (`acmez`) | Shared `Storage` / blind | 1 key + lock/domain | N/A |
| HAProxy 3.2 ACME | own (exp.) | Single instance only | `virt@acme` map | N/A |
| HAProxy Tech Ing. | solver | API watch, maps + reload | 1 row/token | Port 80 (per-Ing. ACL) |
| n42-gateway | solver / own | API watch / `ConfigMap` | Ingress / 1/domain | Port 80 (exempt) |
| Envoy Gateway | solver | Control plane -> xDS | 1 `HTTPRoute`/token | Port 80 (`Exact` wins) |
| Contour | solver | Control plane -> xDS | 1 `Ingress`/token | Port 80 (exact/long wins) |
| acme.sh stateless | stateless | Static config/node | Echoes any token | Port 80 (inferred) |

#### ingress-nginx and Traefik with cert-manager

- **ingress-nginx** (`kubernetes/ingress-nginx`, tag `controller-v1.15.1`, released 2026-03-19;
  the repository is archived and `README.md` notes retirement in March 2026 with "no further
  releases, no bugfixes, and no updates"):
  - *Answer source*: cert-manager solver pods via per-challenge solver `Ingress` objects.
  - *How it serves solver Ingresses* (read in `internal/ingress/controller/store/store.go`,
    `controller.go`, `nginx.go`, `config/config.go`, `template/template.go`,
    `pkg/util/ingress/ingress.go`, `rootfs/etc/nginx/lua/lua_ingress.lua`):
    `config.go` defaults `NoTLSRedirectLocations: "/.well-known/acme-challenge"` and
    `NoAuthLocations: "/.well-known/acme-challenge"`. `template.go` checks
    `isLocationInLocationList` (`strings.HasPrefix(loc.Path, ...)`) and emits
    `set $force_no_ssl_redirect "true"`. `lua_ingress.lua` (`redirect_to_https`) returns `false`
    immediately when `force_no_ssl_redirect` is true, bypassing both `ssl_redirect` and
    `force_ssl_redirect` on port 80 while keeping redirects active on all other paths.
  - *Several replicas / nodes*: every replica runs `SharedIndexInformer` watches (`store.go`) on
    `Ingress`, `IngressClass`, `Service`, and `EndpointSlice`, renders `nginx.conf`, and proxies
    to solver pod endpoints via Lua `upstream_balancer`. Because `IsDynamicConfigurationEnough`
    (`pkg/util/ingress/ingress.go`) only skips reloads when `Backends`, L4 endpoints, or
    `Certificates` change, creating or deleting a solver `Ingress` changes `server.Locations`
    and triggers `nginx -s reload` (`nginx.go`) in every replica; subsequent `EndpointSlice`
    changes push dynamically via `/configuration/backends`.
  - *Concurrent challenges*: `controller.go` merges all `Ingress` paths for the same host into
    `server.Locations` (deduplicated by path and `PathType`), so each challenge's unique path
    `/.well-known/acme-challenge/<token>` gets its own `location` pointing to its solver
    `Service`.
  - *cert-manager self check*: cert-manager's 5 GETs hit port 80 on any replica without TLS
    redirect and are proxied to the challenge's solver pod; retries absorb `nginx -s reload`
    and endpoint propagation lag across replicas (inferred from `Check` and `syncIngress`).
- **Traefik with cert-manager** (`traefik/traefik`, tag `v3.8.0`, released 2026-11-23):
  - *Answer source*: cert-manager solver pods via solver `Ingress` objects watched by
    `pkg/provider/kubernetes/ingress`.
  - *How it serves solver Ingresses* (read in `pkg/provider/kubernetes/ingress/kubernetes.go`,
    `pkg/provider/traefik/internal.go`, `pkg/config/static/entrypoints.go`,
    `docs/content/reference/install-configuration/entrypoints.md`):
    `BuildConfiguration` resolves each solver `Service`'s ready/serving `EndpointSlice` pod
    addresses (skipping services with zero endpoints unless `allowEmptyServices` is set) and
    creates a dynamic router with `Host("<domain>") && Path(...)` (for `Exact`) or
    `PathPrefix(...)` (default for `ImplementationSpecific`).
    **Redirect caveat verified in code**: an entrypoint HTTP-to-HTTPS redirect (`internal.go`,
    `entrypoints.go`) creates a router matching ``HostRegexp(`^.+$`)`` with default priority
    `math.MaxInt - 1`, which overrides Ingress routers unless `allowACMEByPass: true` is set on
    the HTTP entrypoint. With `allowACMEByPass: true`, `internal.go` rewrites the redirect rule
    to ``HostRegexp(`^.+$`) && !PathPrefix(`/.well-known/acme-challenge/`)`` ("automatically
    excludes the ACME challenge path (`/.well-known/acme-challenge/`)").
  - *Several replicas / nodes*: every Traefik pod independently watches the Kubernetes API and
    swaps its in-memory Go router atomically without a process reload.
  - *Concurrent challenges*: each solver `Ingress` gets a unique router key
    (`namespace-name-host+path`) and path rule pointing to its own solver `Service`.
  - *cert-manager self check*: passes on port 80 once all replicas see the solver `Ingress` and
    serving `EndpointSlice` (with `allowACMEByPass: true` when entrypoint redirect is used;
    without it, cert-manager follows the redirect to HTTPS, which fails unless the solver
    `Ingress` is also routed on the HTTPS entrypoint — inferred from `internal.go` and
    `http.go`).

#### Traefik and Caddy built-in ACME clients

- **Traefik built-in ACME** (`traefik/traefik`, tag `v3.8.0`, released 2026-11-23; read in
  `pkg/provider/acme/challenge_http.go`, `provider.go`, `pkg/provider/traefik/internal.go`,
  `docs/content/reference/install-configuration/tls/certificate-resolvers/acme.md`):
  - *Answer source*: own ACME client (`go-acme/lego/v5`). `ChallengeHTTP` keeps active tokens in
    process-local memory (`httpChallenges map[string]map[string][]byte` keyed by
    `[token][domain]`, guarded by `sync.RWMutex`). `internal.go` installs an internal router
    `acme-http` matching ``PathPrefix(`/.well-known/acme-challenge/`)`` to `acme-http@internal`
    with `Priority: math.MaxInt`, beating the entrypoint redirect (`math.MaxInt - 1`). Account
    and certificates are stored in a local `acme.json` file.
  - *Several replicas / nodes*: **not supported in open-source Traefik Proxy**. `acme.md`
    states: "Unfortunately, it is not possible to run multiple instances of Traefik 2.0 with
    Let's Encrypt enabled, because there is no way to ensure that the correct instance of
    Traefik receives the challenge request, and subsequent responses. Early versions (v1.x) of
    Traefik used a KV store to attempt to achieve this, but due to sub-optimal performance that
    feature was dropped in 2.0." It points HA users to Traefik Enterprise or cert-manager.
  - *Concurrent challenges*: supported on a single instance because `httpChallenges` is keyed by
    `[token][domain]` under `sync.RWMutex`.
  - *cert-manager self check*: not applicable (replaces cert-manager; lego talks to the CA
    directly, with an optional `httpChallenge.delay`).
- **Caddy built-in ACME / CertMagic** (`caddyserver/caddy`, tag `v2.11.9`, released 2026-11-05,
  pinning `caddyserver/certmagic` `v0.25.6`, released 2026-09-30; read in Caddy
  `modules/caddyhttp/server.go`, `autohttps.go`, `modules/caddytls/tls.go`, and CertMagic
  `solvers.go`, `httphandlers.go`, `config.go`):
  - *Answer source*: own ACME client (`mholt/acmez/v3`). `caddyhttp/server.go` calls
    `s.tlsApp.HandleHTTPChallenge(w, r)` before any user handlers or automatic HTTP-to-HTTPS
    redirects ("guarantee ACME HTTP challenges; handle them separately from any user-defined
    handlers").
  - *Several replicas / nodes*: `distributedSolver` (`solvers.go`) coordinates a cluster over a
    shared `Storage` backend (shared filesystem, Redis, S3, etc.) and distributed lock. The
    initiating instance writes the challenge JSON to
    `<issuer_prefix>/challenge_tokens/<safe_domain>.json`; any replica receiving an HTTP-01
    request checks local memory (`GetACMEChallenge(identifier)`) first and falls back to
    `Storage` (`getACMEChallengeInfo` in `config.go`), verifying both exact path and `Host`
    ("mitigate DNS rebinding attacks"). Notably, if `DisableDistributedSolvers` is set and the
    local instance did not initiate the challenge, CertMagic falls back to
    `solveHTTPChallengeBlindly` (`httphandlers.go`): a stateless `token + "." + thumbprint`
    reply after checking `allBase64URL(token)`, with a comment quoting RFC 8555 section 8.3 and
    warning that it cannot mitigate DNS rebinding and must guess which CA account to use.
  - *Concurrent challenges*: distinct domains issue concurrently (separate `<safe_domain>.json`
    keys and per-domain locks in `Storage`).
  - *cert-manager self check*: not applicable (replaces cert-manager).

#### HAProxy 3.2 native ACME client and HAProxy Ingress

- **HAProxy 3.2 native ACME client** (`haproxy/haproxy`, tag `v3.2.0`, 2025-05-28, commit
  `e134140d`; also checked `v3.4.0`, 2026-06-03, commit `64a33536`, where ACME remains
  experimental behind `expose-experimental-directives` and adds `dns-01` and `dns-persist-01`;
  read in `src/acme.c`, `doc/configuration.txt` section 12.8 "ACME", and HAProxy Technologies'
  [HAProxyConf write-up][haproxy-acme-32]):
  - *Answer source*: own experimental ACMEv2 client — **stateful, not stateless** (correcting
    the earlier draft summary). At startup HAProxy hashes its account key (`jws_thumbprint` in
    `src/acme.c`); per active HTTP-01 authorization, `acme_add_challenge_map` inserts
    `token -> thumbprint` into an in-memory virtual map (`map virt@acme`) under `PATREF_LOCK`
    and `acme_del_challenge_map` deletes it at task end (`doc/configuration.txt`: "The acme task
    will add entries before validating the challenge and will remove the entries at the end of
    the task."). The frontend answers directly before any HTTPS redirect with
    `http-request return status 200 content-type text/plain lf-string` using
    `%[path,field(-1,/)].%[path,field(-1,/),map(virt@acme)]`. Issued certificates live in memory
    until persisted externally via the stats socket (`dump ssl cert`) or Data Plane API 3.2.
  - *Several replicas / nodes*: **single-instance only**. `virt@acme` is process-local memory
    (not replicated via `peers`), and HAProxy's HAProxyConf write-up states: "This process works
    for single instances of HAProxy. If you have a cluster managed by HAProxy Fusion, you need a
    different solution."
  - *Concurrent challenges*: independent `acme_tasks` run per `crt-store` entry, inserting all
    pending tokens into `virt@acme`; because each entry maps `token -> thumbprint`, multiple
    certificates and even multiple ACME accounts can share one map concurrently
    (`doc/configuration.txt`: "useful to reply to a challenge when there are multiple account
    used").
  - *cert-manager self check*: not applicable (replaces cert-manager).
- **HAProxy Technologies Kubernetes Ingress Controller** (`haproxytech/kubernetes-ingress`, tag
  `v3.4.1`, released 2026-11-19; read in `pkg/route/route.go`,
  `pkg/annotations/ingress/httpsRedirect.go`, `pkg/haproxy/rules/reqRequestRedirect.go`,
  `pkg/ingress/ingress.go`, `pkg/controller/controller.go`,
  `fs/usr/local/etc/haproxy/haproxy.cfg`):
  - *Answer source*: cert-manager solver pods via solver `Ingress` objects.
  - *How it serves solver Ingresses*: each controller writes host/path rows into HAProxy map
    files (`path-exact`, `path-prefix-exact`, `path-prefix`) mapping `<host><path>` to
    `<backend>.<ruleIDs>`. `ssl-redirect` (`httpsRedirect.go`) is enabled per `Ingress` (auto-on
    when `spec.tls` is present) and guarded by that Ingress's rule-ID ACL
    (`reqRequestRedirect.go`), so a cert-manager solver `Ingress` (no `spec.tls`, exact or
    longer path winning the map lookup) does not inherit the main Ingress's HTTPS redirect.
  - *Several replicas / nodes & concurrent challenges*: every replica watches the Kubernetes API
    and writes all concurrent solver paths into its maps; adding a new backend for a solver
    `Service` triggers a HAProxy reload (`controller.go`), while map and server-slot updates can
    use the Runtime API.
  - *cert-manager self check*: passes on port 80 once replicas apply the solver backend and
    endpoints.
- **HAProxy Ingress / n42-gateway** (`jcmoraisjr/haproxy-ingress`, renamed
  `n42-gateway/n42-gateway`, tag `v0.16.4`, released 2026-11-25; read in
  `pkg/converters/ingress/defaults.go`, `rootfs/etc/templates/haproxy/haproxy.tmpl`,
  `pkg/acme/server.go`, `pkg/controller/services/svcacme.go`,
  `pkg/controller/services/cache.go`):
  - *Answer source*: supports **both** cert-manager solver `Ingress`es (defaulting
    `no-tls-redirect-locations` and `no-redirect-locations` to `/.well-known/acme-challenge` in
    `defaults.go`) **and** its own built-in ACME client.
  - *Several replicas / nodes*: in cert-manager mode, every replica watches solver `Ingress`es.
    In built-in ACME mode, only the elected leader runs `svcAcmeClient` (`svcacme.go`) and
    writes active challenges into a shared Kubernetes `ConfigMap` (`cache.go`:
    `config.Data[domain] = uri + "=" + token`). Every replica runs an embedded HTTP server on a
    local Unix socket (`pkg/acme/server.go`) reading that `ConfigMap` from its informer cache,
    and `haproxy.tmpl` routes `acl acme-challenge path_beg /.well-known/acme-challenge/` to
    `use_backend _acme_challenge if acme-challenge` ahead of redirects.
  - *Concurrent challenges*: cert-manager mode supports arbitrary concurrent challenges via
    distinct solver `Ingress`es; built-in ACME mode supports concurrent challenges across
    distinct domains (keyed by `domain` in `config.Data`, one token per domain at a time).
  - *cert-manager self check*: passes on port 80 in cert-manager mode thanks to the default
    `no-tls-redirect-locations`; not applicable in built-in ACME mode.

#### Envoy Gateway and Contour with cert-manager

- **Envoy Gateway** (`envoyproxy/gateway`, tag `v1.10.0`, released 2026-11-06, with cert-manager
  `v1.21.3`; read in `site/content/en/latest/tasks/security/tls-cert-manager.md`,
  `internal/gatewayapi/route.go`, `internal/gatewayapi/sort.go`,
  `internal/xds/translator/route.go`, and cert-manager `pkg/issuer/acme/http/httproute.go`):
  - *Answer source*: cert-manager solver pods via `gatewayHTTPRoute`. Per challenge,
    cert-manager creates a temporary `HTTPRoute` (`GenerateName: "cm-acme-http-solver-"`)
    referencing the Gateway's HTTP listener (`parentRefs`) with `PathMatchExact` on
    `/.well-known/acme-challenge/<token>` forwarding to the solver `Service` on port 8089.
  - *Plain-HTTP redirect interaction*: `internal/gatewayapi/sort.go` sorts routes by Gateway API
    precedence (`Exact > RegularExpression > PathPrefix`, then longest path), so the solver's
    `PathMatchExact` route takes precedence over a `PathPrefix: "/"` HTTP-to-HTTPS redirect
    `HTTPRoute` on the same HTTP listener.
  - *Several replicas / nodes & concurrent challenges*: the Envoy Gateway control plane
    translates all concurrent solver `HTTPRoute`s into Envoy xDS (`RDS`/`CDS`/`EDS`) and pushes
    them dynamically to every Envoy proxy replica with no process reload.
  - *cert-manager self check*: passes on port 80 once the xDS update reaches the Envoy replicas
    and the solver pod endpoints are ready.
- **Contour** (`projectcontour/contour`, tag `v1.33.8`, released 2026-10-31; read in
  `site/content/docs/main/guides/cert-manager.md`, `internal/dag/ingress_processor.go`,
  `internal/dag/httpproxy_processor.go`, `internal/sorter/sorter.go`):
  - *Answer source*: cert-manager solver pods via solver `Ingress` (or `HTTPRoute` when Gateway
    API is enabled).
  - *Plain-HTTP redirect interaction*: `ingress_processor.go` sets
    `HTTPSUpgrade: annotation.TLSRequired(ingress)` per route, and `HTTPProxy` sets
    `HTTPSUpgrade: true` on TLS virtual hosts unless `permitInsecure: true`. Because a solver
    `Ingress` has no TLS or `force-ssl-redirect` annotation (`HTTPSUpgrade: false`) and
    `sorter.go` orders routes by match type (`exact` before `regex` before `prefix`) and longest
    path, `/.well-known/acme-challenge/<token>` is served on plain HTTP while `/` redirects with
    `301`.
  - *Several replicas / nodes & concurrent challenges*: Contour's control plane merges all
    concurrent solver `Ingress`es into the HTTP virtual host in the DAG and streams xDS updates
    to every Envoy pod (DaemonSet or Deployment) with no process reload.
  - *cert-manager self check*: passes on port 80 once xDS propagates to Envoy pods and solver
    endpoints are ready.

#### acme.sh stateless mode in practice and cert-manager with a stateless responder

- **acme.sh stateless mode** (`acmesh-official/acme.sh`, tag `3.1.7`, released 2026-11-19; read
  in `acme.sh` line 6237, wiki
  [Stateless Mode](https://github.com/acmesh-official/acme.sh/wiki/Stateless-Mode), issues
  [#2525](https://github.com/acmesh-official/acme.sh/issues/2525) (2019-10-05) and
  [#4957](https://github.com/acmesh-official/acme.sh/issues/4957) (2024-01-22), HAProxy
  Technologies' blog
  ([2023-07-13](https://www.haproxy.com/blog/improved-support-for-haproxy-with-lets-encrypt)),
  [turbinado.co.uk](https://www.turbinado.co.uk/blog/2025/12/19/acme-stateless-mode/)
  (2025-12-19), and
  [fr-consulting.fr](https://www.fr-consulting.fr/2026/10/20/acme-stateless-mode-multiple-cas/)
  (2026-10-20)):
  - *Answer source*: stateless responder in the web server or proxy returning
    `<token>.<thumbprint>` directly from the request path. In `acme.sh` (`3.1.7`, line 6237),
    `--stateless` performs no file writes and starts no HTTP server
    (`_info "Stateless mode for domain: $d"; _sleep 1`). HAProxy Technologies itself documented
    this pattern for HAProxy before HAProxy 3.2's native ACME existed (using `ACCOUNT_THUMBPRINT`
    in the frontend).
  - *Several replicas / nodes & concurrent challenges*: every node configured with the same
    account thumbprint answers every challenge and any number of concurrent challenges with no
    shared storage, API watch, or reload.
  - *Operational pitfalls seen in practice*:
    - **One thumbprint per host**: HTTP-01 carries only the token, not the account or CA, so a
      stateless responder cannot serve different account keys on the same host (`acme.sh#4957`;
      `fr-consulting.fr`, 2026-10-20). Multiple CAs (e.g. Let's Encrypt and Google Trust
      Services) work on the same host only if they reuse the **same** account private key so the
      JWK thumbprint is identical (also noted in `cert-manager#8372`).
    - **Silent breakage on account key change**: `acme.sh#2525` documents renewal failure after
      an upgrade generated a new account key without warning while NGINX kept serving the old
      thumbprint.
    - **Validation oracle and token sanitization**: RFC 8555 section 8.3 requires validating
      that echoed tokens contain only base64url characters (XSS risk); `turbinado.co.uk` notes
      that a compromised account key turns a stateless responder into a validation oracle for
      any domain pointed at it (mitigated by answering only for configured known hosts and by
      CAA `accounturi` records).
- **cert-manager with a stateless responder** (searches run 2026-11-28:
  `gh search issues --repo cert-manager/cert-manager` for `stateless`, `thumbprint`,
  `"without solver"`, and `"no solver"`; `gh search prs --repo cert-manager/cert-manager
  stateless`; GitHub Discussions GraphQL search on `cert-manager/cert-manager` for `stateless`
  and `thumbprint`; web search for cert-manager stateless HTTP-01):
  - *Findings*: zero PRs, zero GitHub Discussions, and no public production write-ups were found
    with those searches. Exactly **one** feature request exists:
    [`cert-manager/cert-manager#8372`](https://github.com/cert-manager/cert-manager/issues/8372)
    ("HTTP-01 challenge: support stateless http-01 challenge", opened 2025-12-29, still open as
    of 2026-11-28 with label `lifecycle/rotten` added 2026-09-28, zero reactions, zero
    maintainer comments).
  - *Use case in `#8372`*: corporate environments where an external port-80 L7 proxy (e.g.
    HAProxy) redirects HTTP to HTTPS and answers HTTP-01 statelessly so port 80 never enters
    the cluster and no Ingress/HTTPRoute controller serves port 80. The reporter asks for an
    `http01` mode that creates no Ingress or `HTTPRoute` while keeping cert-manager's self
    check: "Either way, CertManager should still perform reachability tests before attempting to
    complete HTTP-01 challenge by trying to reach it. If stateless-http-01 is configured
    correctly on tcp/80 externally, every challenge will pass properly and reachability test
    should succeed."
  - *How cert-manager `v1.21.3` behaves today*: because `Present` (`http.go`, `pod.go`,
    `ingress.go`) requires either `ingress` or `gatewayHTTPRoute` and creates the solver Pod,
    Service, and Ingress without waiting for Pod readiness or Ingress status, while `Check` only
    performs 5 GETs expecting `200` and body `token.thumbprint`, configuring an unused
    `ingressClassName` with `serviceType: ClusterIP` should pass the self check against an
    external/edge stateless responder and then delete the unused solver objects (**inferred from
    code, not tested on kind**; undocumented and unsupported by cert-manager).

### The edge today

- [`Proxy#bindPlainHttpListener`](../../src/main/java/org/sensepitch/edge/Proxy.java) builds the
  port-80 pipeline: `TrackIngressConnectionsHandler`, `HttpServerCodec`,
  [`HttpToHttpsRedirectHandler`](../../src/main/java/org/sensepitch/edge/HttpToHttpsRedirectHandler.java).
  The handler answers a known host with `308` to HTTPS, an unknown host or a request without a
  usable host with `400`, closes every connection after the answer and counts the outcome in
  `sensepitch_plain_http_requests_total`.
- So a challenge request today is redirected to `https://<host>/.well-known/acme-challenge/...`
  and enters routing like any path. There is no code for `/.well-known/acme-challenge/` in
  `src/main`.
- [encrypted-transport.md](encrypted-transport.md): "An ACME HTTP-01 responder ... belongs into
  this pipeline as well, next to the redirect, not into routing." The port-80 pipeline has no
  upstream today.

## Options

### A. Stateless answer in the port-80 pipeline

A handler in front of `HttpToHttpsRedirectHandler` answers `GET` (and `HEAD`) of
`/.well-known/acme-challenge/<token>` for a known host with 200, `text/plain` and the body
`<token>.<thumbprint>`; a token that is not base64url gets 404 (RFC 8555, section 8.3: "It
MUST NOT contain any characters outside the base64url alphabet and MUST NOT include base64
padding characters"). Everything else goes on to the redirect. cert-manager is
configured so that its solver objects serve nothing, e.g. `ingressClassName` of a class nobody
serves and `serviceType: ClusterIP`; its pods and Services still start and are removed.

- For: no forwarding of plaintext, no upstream and no Kubernetes API from the public process;
  every node answers every challenge, also concurrent ones and all CA network paths; works the
  same for a host ACME client that supports it (acme.sh); small, testable on an
  `EmbeddedChannel`; the cert-manager self check passes through the same handler.
- Against: the edge needs the thumbprint of each ACME account in use; because the HTTP-01
  request carries only the token, a stateless responder can return only **one** thumbprint per
  host (not a list for one host — multiple CAs on the same host work only by reusing the same
  account private key, and rotating an account key requires updating the edge before switching
  the issuer). It answers for any token, so any order of that account validates for the hosts
  the edge serves, which only the holder of the account's private key, cert-manager, can place
  (the thumbprint itself is public, every answer carries it). cert-manager does not document or
  support this mode (see `#8372`); it relies on its self check and the CA seeing the right body.

### B. Forward to the solver pods through one Service

A Service with a fixed name in the Certificate's namespace selects
`acme.cert-manager.io/http01-solver: "true"`; the edge forwards the challenge path to it.

- B1, a normal Service: each connection lands on a random solver pod, which answers 404 for
  the other challenges. Works only while one challenge of the namespace is pending; a
  certificate with two names fails some of the five self checks and CA paths.
- B2, a headless Service (`clusterIP: None`): the edge resolves all ready pod addresses and
  tries them until one answers 200. Works for concurrent challenges, but the port-80 pipeline
  gets an upstream, DNS resolution and a fan-out with timeouts; one Service per namespace that
  issues certificates. That a Service selects pods of its own namespace only is inferred, not
  read.

### C. Watch the solver Ingresses through the Kubernetes API

cert-manager creates an Ingress per challenge with an `ingressClassName` reserved for the edge;
the edge watches Ingresses of that class and forwards the exact host and path to the named
Service on port 8089. `name` mode (D) is the same with one Ingress edited in place.

- For: what cert-manager documents; no account knowledge in the edge.
- Against: the public process needs RBAC to list and watch Ingresses and a Kubernetes client,
  either a new dependency or a hand-written watch over the JDK `HttpClient`; it is a slice of
  the parked controller; the port-80 pipeline forwards plaintext to an upstream.

### E. Files from a directory (webroot)

The edge serves `/.well-known/acme-challenge/<token>` from a directory an ACME client writes,
like certbot's webroot. Does not fit cert-manager. On several nodes the file must be on all of
them, by shared storage or a client per node. For the standalone host setup it is an
alternative to A.

### F. DNS-01

No port-80 code at all, wildcards possible, and none of the problems above: no concurrent
challenges to route, no CA network path that must reach a particular node, no self check
through the node addresses. Needs a DNS provider with an API supported by cert-manager (built
in or webhook) and its credentials in the cluster. The Gateway API plan needs such a provider
anyway, external-dns publishes the node addresses (`1-architecture.md`, "Exposure variants").
The write access of the credentials can be narrowed with a CNAME of `_acme-challenge.<host>` to
a separate zone or an acme-dns server, which cert-manager supports (from its documentation,
not tried here). Chosen for item 12 on 2026-11-29.

### G. A separate ingress controller for port 80 only

A second controller owns port 80 on the ingress nodes (DaemonSet, `hostPort` 80), redirects to
HTTPS and serves cert-manager's solver Ingresses as documented; with the Gateway API, a port-80
`Gateway` of another GatewayClass that the `gatewayHTTPRoute` solver attaches to. The edge binds
443 only.

- For: no edge code; cert-manager's documented path; works with the standalone chart; port 80
  works while the edge has no certificate yet (see below).
- Against: ingress-nginx is retired (see above), so Traefik with `allowACMEByPass`, HAProxy or
  n42-gateway; a second public-facing component to patch and monitor; port 80 loses the edge's
  known-host check (`400` for an unknown host) and `sensepitch_plain_http_requests_total` unless
  configured there; plaintext is forwarded to the solver pods, outside the edge, so the
  invariant of [encrypted-transport.md](encrypted-transport.md) holds for the edge only.
- The fallback if HTTP-01 is needed before the Gateway API controller; simpler than B2 and C.

## With the Gateway API controller

HTTP-01 does not work out of the box with the planned controller. cert-manager's
`gatewayHTTPRoute` solver is an `HTTPRoute` on the HTTP listener that forwards the challenge path
in plaintext to the solver Service on port 8089, and
[2-gateway-api-scope.md](../kubernetes-support/2-gateway-api-scope.md) gives every HTTPRoute on
an `HTTP` listener that does more than redirect `Accepted: False`.

Supporting it needs an exception for the HTTP-01 request: the controller treats HTTPRoutes on an
`HTTP` listener specially. It does not translate them into Sensepitch routes, routing stays
HTTPS only, but into the special handling the port-80 pipeline needs, an ACME challenge entry
next to the redirect. The controller already watches HTTPRoutes, so the main cost of option C is
gone. The entry can:

- forward the exact challenge path to the solver Service: the port-80 pipeline gets an upstream
  for that path only;
- or answer itself from a token→key map, which the controller takes from cert-manager's
  `Challenge` resources (`spec.token`, `spec.key`, `spec.dnsName`) and sends in the snapshot,
  like HAProxy 3.2's `virt@acme` map but on every node. Nothing is forwarded in plaintext; the
  solver objects still have to serve nothing, as in A (inferred, not tried on kind).

HTTP-01 is expected to be the only such exception, because it is the only exchange that by its
nature happens before HTTPS exists. The same nature means the edge must start and answer port
80 for a host that has no certificate yet. It can since 2026-11-30:
[`SslSetup.build`](../../src/main/java/org/sensepitch/edge/SslSetup.java) accepts a known host
whose Let's Encrypt files are missing and answers it with the default certificate (formerly
`TODO.md` item 18); before, the startup failed and a reload adding the host was rejected.

## Choices

- Mechanism:
  - [ ] A, stateless answer in the port-80 pipeline
  - [ ] B2, forward to the solver pods through a headless Service
  - [ ] C, watch the solver Ingresses of a reserved class
  - [x] F, back to DNS-01 (2026-11-29)
  - [ ] G, a separate ingress controller for port 80 only
- Source of the thumbprint, if A (note: one thumbprint per host — a list cannot be returned in
  one HTTP-01 body, so multiple accounts on the same host need either a shared account key or
  per-host mapping):
  - [ ] configured string (or per-host map), e.g. `listen.acme.accountThumbprint`
  - [ ] computed by the edge from the mounted account key Secret (RFC 7638 JWK thumbprint),
    which puts the account private key into the public process
- Unknown host on the challenge path, if A:
  - [ ] `400`, as the redirect does today
  - [ ] answer anyway (the key authorization is public)
- Counting, if A:
  - [ ] a new outcome `acme_challenge` of `sensepitch_plain_http_requests_total`
  - [ ] no separate count

## Verification plan

- Unit tests on an `EmbeddedChannel`: answer, `HEAD`, a token outside base64url, an unknown host,
  other paths still redirected, the connection closed after the answer.
- On kind: cert-manager with an in-cluster ACME test server (Pebble) and an Issuer configured as
  chosen; verify issuance with two names in one certificate, which is the concurrent case. This
  also confirms the self check through the node address and, if A is chosen, the unused
  `ingressClassName` workaround with cert-manager (inferred above, not tested); the challenge
  key format (`token.thumbprint`) is already confirmed from `third_party/forked/acme/acme.go`.

## Notes

- The plain HTTP redirect builds its port from `listen.httpsPort`; with item 9's `hostPort` 443
  to container port 17443 the `Location` would carry `:17443`. Recorded in `IDEAS.md`, not part
  of this item. Fixed on 2026-11-29: `listen.redirectHttpsPort` sets the port of the redirect,
  the chart sets it to 443.

[haproxy-acme-32]: https://www.haproxy.com/user-spotlight-series/automating-certificate-management-with-haproxy-3-2-s-native-acme-support-and-data-plane-api-3-2
