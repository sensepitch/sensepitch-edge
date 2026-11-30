# Redirect of a bare host to `www.` (draft)

**Draft, the choices below are open for the user.** This document covers the redirect that
[`UnservicedHost`](../../src/main/java/org/sensepitch/edge/UnservicedHost.java) sends for a bare
host such as `example.org` when only `www.example.org` is served: today every request path other
than `/` is redirected permanently to `https://www.example.org/NOT_FOUND`, so the path and the
query are lost. It records what the code does, how comparable servers and the Gateway API
redirect a bare host, and the options. The row "`listen.hosts` (extra hosts redirected to
`www.` by `UnservicedHost`)" of
[3-gap-analysis.md](../kubernetes-support/3-gap-analysis.md) assumed a redirect that keeps the
path; Kubernetes item 16 in `TODO.md` (port the production configurations) depends on which
behaviour is wanted.

## Purpose and scope

The edge serves sites keyed by host. A host that only has to be accepted, e.g. the bare domain
of a `www.` site, is listed in `listen.hosts`: it is a known host, so
[`SanitizeHostHandler`](../../src/main/java/org/sensepitch/edge/SanitizeHostHandler.java) lets
it through and the certificate covers it, but no site serves it. `UnservicedHost` answers it.

The question: should `https://example.org/products/42?utm=x` lead to
`https://www.example.org/products/42?utm=x`, as the usual bare-to-`www` redirect does, or to
`https://www.example.org/NOT_FOUND` as today? Bounds:

- A permanent redirect is cached by browsers and taken over by search engines, so a change of
  the target is visible to operators and users; the README marks behaviour changes with a dated
  note.
- The edge must not build an open redirect: the target host stays the configured `www.` host,
  only the path and the query of the request may be appended.
- The `/NOT_FOUND` rule of `unservicedHost.defaultLocation` (a different site for any host the
  edge does not serve) is a separate decision and stays as it is.

## Overview

What the code does on `main` (ea1b05a, read 2026-11-29):

- [`EdgeState.java:69-80`](../../src/main/java/org/sensepitch/edge/EdgeState.java):
  `unservicedHost.servicedDomains` defaults to the hosts of the sites; the known hosts are the
  site hosts plus `listen.hosts`.
- [`UnservicedHost.java:34-39`](../../src/main/java/org/sensepitch/edge/UnservicedHost.java):
  for every serviced host `www.X` whose bare host `X` is not serviced, the constructor maps `X`
  to the target `"https://www." + X`, without a port and without a trailing slash.
- `UnservicedHost.java:69-73`: a request for `X` gets `301 Moved Permanently` to that target;
  any other unserviced host gets `307` to `defaultLocation`, or a `404` without one.
- `UnservicedHost.java:78-82`: when `request.uri()` is not exactly `"/"`, the target gets
  `NOT_FOUND_URI` (`/NOT_FOUND`) appended. The comment says "undefined URL should not do a
  redirect and result in status 200". The rule is shared with `defaultLocation`. The query is
  never copied: `/?utm=x` is not `"/"` and also ends at `/NOT_FOUND`; an absolute-form target
  (`https://example.org/x`) too.
- `UnservicedHost.java:83-87`: the response sets `Connection: close` and is written with
  `ctx.writeAndFlush(response)` without a close listener; `skipFollowingContent` drops a body.
  The close comes from
  [`IngressTimeoutHandler`](../../src/main/java/org/sensepitch/edge/IngressTimeoutHandler.java),
  which sits in front of it ([`Proxy.java:750`](../../src/main/java/org/sensepitch/edge/Proxy.java)
  adds `UnservicedHost.Handler` later): at the response head it computes `keepAlive` false for a
  response that is not keep-alive (`IngressTimeoutHandler.java:285-291`), and the listener of
  the last content's write closes the connection (`IngressTimeoutHandler.java:340-343`). For a
  request with a body still arriving it closes after the request instead (`closeAfterRequest`).
- The plain HTTP listener does keep the path and the query:
  [`HttpToHttpsRedirectHandler.java:100-117`](../../src/main/java/org/sensepitch/edge/HttpToHttpsRedirectHandler.java)
  appends the raw path and query. So `http://example.org/products/42` first gets `308` to
  `https://example.org/products/42`, then `301` to `https://www.example.org/NOT_FOUND`.

Recorded by committed tests in
[`CompleteTest`](../../src/test/java/org/sensepitch/edge/CompleteTest.java), through the
production pipeline (`CompleteTest.Steps`, `Proxy#addHttpHandlers`), with a site
`www.example.org` and `listen.hosts: [example.org]`. `wwwRedirectDropsPathAndQuery` covers the
`GET` rows, `wwwRedirectOfPostWithBody` and `wwwRedirectOfPostClosesAfterTheBody` the `POST`:

| Request for `example.org` | Status | `Location` | `Connection` | Closed |
|---|---|---|---|---|
| `GET /` | 301 | `https://www.example.org` | `close` | yes |
| `GET /products/42` | 301 | `https://www.example.org/NOT_FOUND` | `close` | yes |
| `GET /?utm=x` | 301 | `https://www.example.org/NOT_FOUND` | `close` | yes |
| `GET /a?b=c` | 301 | `https://www.example.org/NOT_FOUND` | `close` | yes |
| `GET https://example.org/x` | 301 | `https://www.example.org/NOT_FOUND` | `close` | yes |
| `POST /form`, `Content-Length` body | 301 | `https://www.example.org/NOT_FOUND` | `close` | after body |

What the tests verify beyond the table:

- The `POST` is answered on its head. When the body follows later, the connection stays open
  until the `LastHttpContent` is read and closes then; no second response is written and the
  request log has one line, `301`. Removing the `closeAfterRequest` close in
  `IngressTimeoutHandler` fails both `POST` tests, so the close path the code reading above
  describes is the one taken.
- The body parts are released (reference count 0), dropped by `skipFollowingContent`.
- The request log records the request target as received: `/` for `/?utm=x` (the path without
  the query), `/a` for `/a?b=c`, and `https://example.org/x` for the absolute form.
- `defaultLocationSendsQueryToNotFound`: `defaultLocation` sends `/?utm=x` to `/NOT_FOUND` too.
- Changing the code to append the request target instead of `/NOT_FOUND` fails all four new
  tests and `redirectUnserviced`.

Still inferred, not tested: the behaviour on real sockets (the tests use an `EmbeddedChannel`
with the HTTP objects already decoded), and what browsers and crawlers do with the `301`.

## Design decisions

### Open: what the bare host's redirect keeps

- [ ] A. Keep the path and the query: `https://www.X` + the raw path and query of the request,
  as the plain HTTP listener, NGINX, Caddy and the Gateway API do (see below). A
  `www.` site that does not have the path answers it itself, e.g. with its own `404`. Google's
  site-move guidance asks for each old URL to map to its equivalent.
- [ ] B. Keep today's `/NOT_FOUND` for every path but `/`. Nothing changes for clients; the
  gap analysis row is corrected instead, and the Gateway API mapping needs a `ReplaceFullPath`
  rule as for `defaultLocation`.
- [ ] C. Configurable, e.g. a key under `unservicedHost`, default A or B. More surface for a
  choice that, by the sources below, has one common answer.

### Open: the status for methods other than `GET` and `HEAD`

- [ ] Keep `301` for every method. RFC 9110 lets a user agent turn a `POST` into a `GET` after
  a `301`, so a form posted to the bare host loses its body.
- [ ] `308` for every method, or `301` for `GET`/`HEAD` and `308` for the others. `308` keeps the
  method; RFC 9110 notes it "might not be recognized everywhere". Google treats both as
  permanent.

### Open: a changed `Location` as a breaking change

- [ ] Treat option A as a breaking change with a dated README note ("Before <date> a bare host
  redirected every path but `/` to `/NOT_FOUND`"), because a cached `301` and bookmarks of
  `/NOT_FOUND` stay.
- [ ] Treat it as a bug fix, mentioned in the README without a migration step.

## Implementations investigated

All read 2026-11-29; quotes are verbatim.

- RFC 9110, HTTP Semantics, June 2022,
  [section 15.4](https://www.rfc-editor.org/rfc/rfc9110.html#section-15.4):
  - 15.4.2 (301): "The 301 (Moved Permanently) status code indicates that the target resource
    has been assigned a new permanent URI"; "For historical reasons, a user agent MAY change the
    request method from POST to GET for the subsequent request."; "A 301 response is
    heuristically cacheable".
  - 15.4.9 (308): "indicates that the target resource has been assigned a new permanent URI";
    note: "This status code is much younger (June 2014) than its sibling codes and thus might
    not be recognized everywhere." 307 and 308 "were later added to unambiguously indicate
    method-preserving redirects" (15.4).
  - Nothing in 15.4 says whether the path is kept; that is up to the server.
- Gateway API, `HTTPRequestRedirectFilter` in `apis/v1/httproute_types.go`, tags
  [v1.4.0](https://raw.githubusercontent.com/kubernetes-sigs/gateway-api/v1.4.0/apis/v1/httproute_types.go)
  and
  [v1.5.0](https://raw.githubusercontent.com/kubernetes-sigs/gateway-api/v1.5.0/apis/v1/httproute_types.go):
  `Hostname`: "When empty, the hostname in the `Host` header of the request is used."; `Path`:
  "When empty, the request path is used as-is." `StatusCode` defaults to 302; the enum is
  `301;302` in v1.4.0 and `301;302;303;307;308` in v1.5.0. The filter's comments do not mention
  the query string (whether implementations keep it is not verified here).
- NGINX docs (pages undated, read on nginx.org):
  [Converting rewrite rules](https://nginx.org/en/docs/http/converting_rewrite_rules.html) calls
  a rewrite for the bare host "a wrong, cumbersome, and ineffective way" and shows a separate
  server with `return 301 http://www.example.org$request_uri;`.
  [`$request_uri`](https://nginx.org/en/docs/http/ngx_http_core_module.html#var_request_uri) is
  the "full original request URI (with arguments)".
  [`return`](https://nginx.org/en/docs/http/ngx_http_rewrite_module.html#return): "The code 308
  was not treated as a redirect until version 1.13.0."
- Caddy: [`redir`](https://caddyserver.com/docs/caddyfile/directives/redir) "preserve the
  existing URI by appending the" `{uri}` placeholder, e.g. `redir https://example.com{uri}`;
  `permanent` is "`301 Moved Permanently`"; 307 and 308 "should be used if the method must be
  the same in the second request"; "Caddy uses `308` as the status code in its automatic HTTP
  to HTTPS redirects". `{uri}` is `{http.request.uri}`
  ([concepts](https://caddyserver.com/docs/caddyfile/concepts)), "The full request URI"
  ([`modules/caddyhttp/app.go` at v2.10.2](https://raw.githubusercontent.com/caddyserver/caddy/v2.10.2/modules/caddyhttp/app.go)),
  with `{http.request.uri.query}` "The query string (without `?`)" listed separately.
- Google Search Central (pages without a visible update date):
  [Redirects and Google Search](https://developers.google.com/search/docs/crawling-indexing/301-redirects):
  "The `301` and `308` status codes mean that a page has permanently moved to a new location."
  [Site moves with URL changes](https://developers.google.com/search/docs/crawling-indexing/site-move-with-url-changes):
  "It's important to map your old site's URLs to the URLs for the new site."; "Don't redirect
  many old URLs to one irrelevant single URL destination, such as the home page of the new
  site."; this "might be treated as a soft 404 error."

Evidence versus inference: the quotes above are what the sources say. That every one of them
keeps the path for a bare-to-`www` redirect is read from NGINX, Caddy and the Gateway API; that
a redirect of all paths to `/NOT_FOUND` counts as a soft 404 for Google is an inference from the
site-move page, which speaks of a site move, not of a bare host.

## Alternatives considered

- Answer the bare host with the `www.` site directly (serve both hosts): no redirect at all.
  Already possible by listing `X` as a site host; then `bareDomainServicedNextToWww_passesThrough`
  applies. It splits the canonical URL, which the redirect exists to avoid.
- Keep `/NOT_FOUND` only for paths the `www.` site does not route: the edge would need to know
  the site's paths; a site with an upstream answers unknown paths itself anyway.

## Limitations

- The edge adds no port to the target: a `www.` site reached on another port than 443 is
  redirected to 443. Unchanged by all options.
- `Location: https://www.X` for `/` has no trailing slash; clients treat the empty path of an
  `https` URI as `/`. Unchanged by all options.
- The Gateway API filter's handling of the query is not specified in the comments read; an
  exact port to Gateway API with option A depends on the implementation.

## Planned improvements

The steps are in `TODO.md`, Kubernetes item 16, "Redirect of a bare host to `www.`". The
reproducing tests exist (see the overview); the change waits for the choices above, and the
tests in `CompleteTest` then change with it.
