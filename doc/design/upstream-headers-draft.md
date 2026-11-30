# Headers sent to the upstream (draft)

**Draft, researched 2026-11-29, decided by the maintainer on 2026-11-30, implemented on
2026-11-30, see "Per-group enable flags".** This is
the research for the `TODO.md` entry "Headers sent to the upstream: research what edge proxies add"
under "Ingress, HTTP". It covers the headers the edge adds to a request before it forwards it, today
set by [`IpTraitsHandler`](../../src/main/java/org/sensepitch/edge/IpTraitsHandler.java),
[`Deflector`](../../src/main/java/org/sensepitch/edge/Deflector.java),
[`DetectCrawler`](../../src/main/java/org/sensepitch/edge/DetectCrawler.java), the fingerprint
handlers and `DownstreamHandler.addProxyHeaders`
([`DownstreamHandler`](../../src/main/java/org/sensepitch/edge/DownstreamHandler.java)), and
stripped from client requests by
[`StripEdgeHeadersHandler`](../../src/main/java/org/sensepitch/edge/StripEdgeHeadersHandler.java).
The current list is in the README, "Headers sent to the upstream".

## Purpose and scope

The crawler change replaced the combined `Sp-Ip-Traits` header by one header per property
(`Sp-Crawler-Vendor`, `-List`, `-Tier`, `-Types`), see
[known-crawlers-draft.md](known-crawlers-draft.md), "Separate headers and log fields instead of a
traits header". One header per property is easy to read and to query, but each header costs on
both sides: bytes on every forwarded request, header parsing and table space in the upstream,
and limits like a maximum header count or size in the upstream server. It is open whether the
edge should send fewer, more compact headers, and which by default.

Questions for the research:

- Which headers do comparable edge proxies and CDNs add to the request towards the origin, e.g.
  client address, country, ASN, bot or crawler verdict, TLS fingerprint? One header per value,
  or structured values?
- Which of them are sent by default, which only when configured?
- Which configuration options exist: switching single headers on or off, renaming them, a
  prefix, a compact or structured form?
- How do they keep a client from sending these headers itself?
- What does a typical upstream accept: header count and size limits of common servers and
  frameworks.

Bounds from the project:

- A client must never be able to set an edge header, see `StripEdgeHeadersHandler`.
- Header values from untrusted or external data are validated, not escaped, see
  [fields-packed-into-one-value.md](../antipatterns/fields-packed-into-one-value.md).
- Changing a header name or format is a breaking change for upstreams and is listed in the
  README upgrade notes.

## Overview

What the edge adds today, from the code on `main` (ea1b05a), and what it costs. The upstream
connection is HTTP/1.1 (`HttpClientCodec` in `DefaultUpstream`), so every header line costs its
name, `: `, the value and CRLF, with no header compression. The numbers are calculated, not
measured on the wire: name length + value length + 4 bytes per line, with the example values
below (a Python script on 2026-11-29).

| Request | Edge headers | Bytes | Of which names and separators |
|---|---|---|---|
| Admitted human: `Sp-Traffic-Type: human`, a 30 character `Sp-Admission-Token`, `Sp-Country: DE`, `Sp-Asn: 3320` | 4 | 106 | 65 |
| Crawler bypass by IP: traffic type `bot`, `Sp-Protection-Bypass: crawler-ip-match`, country, ASN `15169`, the four `Sp-Crawler-*` of the README example | 8 | 225 | 146 |
| Every `Sp-` header that can occur together, without the raw fingerprints, values as long as they get in practice (an upper bound, not a typical request) | 14 | 501 | 278 |
| `Sp-Ja4-Raw` with the JA4 specification example (195 characters) | +1 | +209 | 14 |
| `X-Forwarded-For` and `X-Forwarded-Proto`, set on every forwarded request (IPv4 / IPv6) | 2 | 57 / 83 | |

- The typical case is one of the first two rows. Fingerprints are off by default, the admission
  history only follows an expired admission, an ingress pattern only a wildcard host.
- `Sp-Fingerprint-Sp1-Raw` holds the header names of the client request, so its size is bounded
  only by the edge's own `listen.connection.maxHeaderSize` (default 8192) for the client
  request. With both raw fingerprints on, a request the edge accepted can exceed an 8 KiB limit of
  the upstream (inferred from the sizes, not tested).
- Against the limits below, the edge headers are small: 4 to 14 of the 100 fields Apache and
  Tomcat allow by default, and 106 to 501 bytes of an 8 KiB header limit. The client's own
  headers, chiefly cookies, are the larger part. An edge header line is never near the 8 KiB
  per-line limit of NGINX and Apache, except the raw SP1 fingerprint, which can come close.
- A compact form saves little. The crawler row as one RFC 9651 dictionary, e.g.
  `Sp-Client: country=US, asn=15169, crawler-vendor=example-search, crawler-list=crawler,
  crawler-tier=1, crawler-types=(search-engine-crawler seo-tool)`, is 151 bytes against 163 for
  the six separate lines it replaces, 7 %; with all values as quoted strings 161 bytes. Most of
  the bytes are the values and the keys, which a dictionary repeats.

## Implementations investigated

All pages read on 2026-11-29. Quotes are verbatim and short; what is not quoted is a summary of
the page, and inferences are marked.

### Cloudflare

[HTTP headers](https://developers.cloudflare.com/fundamentals/reference/http-headers/) (page
`dateModified` 2026-11-15) and
[Managed Transforms reference](https://developers.cloudflare.com/rules/transform/managed-transforms/reference/)
(`dateModified` 2026-09-24).

- One header per value, prefix `CF-`. Sent by default: `CF-Connecting-IP`, `X-Forwarded-For`,
  `CF-Ray`, `CF-Visitor` (a JSON object with a `scheme` key), `X-Forwarded-Proto`.
- Opt-in, one switch per group ("Managed Transforms"), not per header:
  - "Add visitor location headers": `cf-ipcity`, `cf-ipcountry`, `cf-ipcontinent`,
    `cf-iplongitude`, `cf-iplatitude`, `cf-region`, `cf-region-code`, `cf-metro-code`,
    `cf-postal-code`, `cf-timezone`. `CF-IPCountry` alone also comes with the IP geolocation
    setting.
  - "Add bot protection headers": `cf-bot-score`, `cf-verified-bot`, `cf-ja3-hash`, `cf-ja4`;
    "Requires an Enterprise plan with Bot Management enabled."
  - "Add TLS client auth headers": 17 `cf-cert-*` headers.
  - "Add "True-Client-IP" header", Enterprise only.
  - "Remove visitor IP headers" removes `cf-connecting-ip`, `x-forwarded-for` and
    `true-client-ip`, the opposite direction.
- No renaming and no prefix option was found on these pages.
- Client values: `X-Forwarded-For` from the client is kept and appended to; for
  `X-Forwarded-Proto`, "If the client set a different value, it will be overwritten." What
  happens to a client's own `CF-Connecting-IP` is not stated on the page.

### AWS CloudFront

[Add CloudFront request headers](https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/adding-cloudfront-headers.html)
(no page date shown).

- One header per value, prefix `CloudFront-`: `CloudFront-Viewer-Address` (address and port, e.g.
  `198.51.100.10:46532`), `-ASN`, `-Country`, `-City`, ten more location headers,
  `CloudFront-Is-*-Viewer` device flags, `CloudFront-Viewer-JA3-Fingerprint`,
  `CloudFront-Viewer-JA4-Fingerprint`, `CloudFront-Viewer-Header-Order`, `-Header-Count`.
- Two structured exceptions: `CloudFront-Viewer-TLS` is positional,
  `{SSL/TLS_version}:{cipher}:{handshake_information}`, and `CloudFront-Viewer-TLS-Details` is a
  JSON object with six keys.
- All opt-in, per header: "To receive these headers at your origin but not include them in the
  cache key, use an origin request policy." The address, ASN and TLS headers can be added "in an
  origin request policy, but not in a cache policy".
- Non-ASCII values are percent encoded, except `CloudFront-Viewer-ISP`, which "CloudFront
  doesn't percent-encode".
- What happens to a client that sends a `CloudFront-Viewer-*` header itself is not stated on this
  page.

### Akamai

[Content Targeting (EdgeScape)](https://techdocs.akamai.com/property-mgr/docs/content-tgting)
(`updatedAt` 2026-11-10).

- One packed header: "The edge server sends the information to your origin in the
  `X-Akamai-Edgescape` request header". Its example is comma separated `key=value` pairs,
  "georegion=1,country_code=reserved,region_code=reserved," and so on, with location, network,
  ASN and throughput fields.
- Opt-in per property: "Specifying the behavior itself enables it." Two sizes: "You can choose
  to send the basic data set or all available EdgeScape data".
- A field without a value stays in the header empty. This is the form the antipattern document
  describes: every origin needs a parser for Akamai's own syntax, not RFC 9651.

### Fastly

[Fastly-Client-IP](https://www.fastly.com/documentation/reference/http/http-headers/Fastly-Client-IP/)
(no page date shown).

- Fastly adds `Fastly-Client-IP` with `client.ip` when the request does not have it, and keeps a
  value the client sent: "The value is not protected from modification at the edge of the Fastly
  network." The page shows the VCL that overwrites it on the first visit as the remedy.
- Fastly's geolocation variables and whether a service must set them as headers itself were not
  read.

### Google Cloud Load Balancing

[Create custom headers](https://docs.cloud.google.com/load-balancing/docs/https/custom-headers)
(no page date shown).

- Nothing by default: "To enable custom headers, you specify a list of headers in a property of
  the backend service or backend bucket."
- The operator chooses the name and the value; a value "can include one or more variables,
  enclosed in curly braces", e.g. `{client_region}`, `{client_city}`, `{asn}`,
  `{tls_ja3_fingerprint}`, `{tls_ja4_fingerprint}`, `{client_ip_address}`. One header per value
  or several values in one header are both possible, the operator decides.
- Client values: "Headers added by the load balancer overwrite any existing headers that have the
  same name."
- Limits: 16 custom request headers and 8 KB for them per backend service.

### Envoy, NGINX and the standard `Forwarded`

- Envoy, [HTTP header manipulation](https://www.envoyproxy.io/docs/envoy/latest/configuration/http/http_conn_man/headers)
  (1.41.0-dev): `x-forwarded-for` is appended to only with `use_remote_address`; then Envoy also
  sets `x-envoy-external-address` to the trusted client address, and `x-envoy-internal` "is
  removed (if it was present in the incoming request)". `xff_num_trusted_hops` trusts proxies in
  front. The page does not mention RFC 7239 `Forwarded`.
- NGINX, [ngx_http_proxy_module](https://nginx.org/en/docs/http/ngx_http_proxy_module.html):
  adds no client headers by itself; the operator writes `proxy_set_header` lines, e.g. with
  `$proxy_add_x_forwarded_for`, "the "X-Forwarded-For" client request header field with the
  $remote_addr variable appended to it". "If the value of a header field is an empty string then
  this field will not be passed", which is how a client header is removed.
- [RFC 7239](https://www.rfc-editor.org/rfc/rfc7239.html) (June 2014, Standards Track)
  standardizes `Forwarded` with `by`, `for`, `host`, `proto`, to replace the `X-Forwarded-*`
  headers. IPv6 addresses are quoted and in square brackets. It warns: "The "Forwarded" HTTP
  header field cannot be relied upon to be correct."
- HAProxy 3.2 (`option forwardfor`, `option forwarded`): the
  [configuration manual](https://docs.haproxy.org/3.2/configuration.html) was opened, but the
  page reader did not reach these sections (612 157 characters, read up to `log-format`), so
  nothing is claimed about HAProxy here.

### RFC 9651 Structured Field Values

[RFC 9651](https://www.rfc-editor.org/rfc/rfc9651.html) (September 2024, obsoletes RFC 8941) is
the standard form for a new structured header, "intended to make it easier and safer to define
and handle HTTP header and trailer fields".

- A Dictionary is an ordered map: "Member keys cannot contain uppercase characters."
- Values: Integers up to 15 digits, Tokens (the `token` characters "plus the ":" and "/"
  characters", starting with a letter or `*`), Strings ("Non-ASCII characters are not directly
  supported in Strings"), Inner Lists for a list value such as the crawler types.
- Failure is all or nothing: "When parsing fails, the entire field is ignored". A dictionary
  header carrying country, ASN and crawler would lose all of them on one bad value, where
  separate headers lose one.
- Inferred: the values the edge sends today are already valid Tokens or Integers (country and
  JA4 are tokens, ASN and tier integers; vendor, list and type names are visible ASCII without
  whitespace, `,` or `/` by the release check of
  [known-crawlers-draft.md](known-crawlers-draft.md), but a name that starts with a digit is
  not a Token and would need a String). So a dictionary needs no escaping if the release check
  also requires a leading letter, or if the names are always sent as Strings.

### Header limits of upstream servers

| Server | Version read | Count | Size | Source |
|---|---|---|---|---|
| NGINX | current docs, no version shown | none | one line within one buffer, `large_client_header_buffers 4 8k`; "A request header field cannot exceed the size of one buffer as well, or the 400 (Bad Request) error" | [core module](https://nginx.org/en/docs/http/ngx_http_core_module.html) |
| Apache httpd | 2.4 | `LimitRequestFields 100` | `LimitRequestFieldSize 8190` per line | [core](https://httpd.apache.org/docs/2.4/mod/core.html) |
| Tomcat | 11.0.29 | `maxHeaderCount`, "If not specified, a default of 100 is used." | `maxHttpHeaderSize` "is set to 8192 (8 KiB)", request line and all headers | [HTTP connector](https://tomcat.apache.org/tomcat-11.0-doc/config/http.html) |
| Node.js | 26.13.1 | `server.maxHeadersCount`, default 1000 | `maxHeaderSize` "Default: 16384 (16 KiB)" | [http](https://nodejs.org/api/http.html) |
| Go `net/http` | go1.27.4 | none found | `DefaultMaxHeaderBytes = 1 << 20` (1 MB) | [net/http](https://pkg.go.dev/net/http) |
| Jetty | 12.0.35 | not read | `requestHeaderSize`, the default is not on the Javadoc page | [HttpConfiguration](https://javadoc.jetty.org/jetty-12/org/eclipse/jetty/server/HttpConfiguration.html) |

The tight limits are Apache's and Tomcat's 100 fields and the 8 KiB of NGINX (per line), Apache
(per line) and Tomcat (all headers together). Apache and Tomcat are common behind a proxy.

### Summary of the evidence

- Every product investigated sends one header per value with a vendor prefix, except Akamai's
  packed `X-Akamai-Edgescape` and CloudFront's two TLS headers. None uses RFC 9651 for these
  headers.
- On by default is only the client address (Cloudflare `CF-Connecting-IP`, `X-Forwarded-For`;
  Fastly `Fastly-Client-IP`). Location, ASN, bot verdict and TLS fingerprints are opt-in
  everywhere, per group (Cloudflare), per header (CloudFront) or per header and value template
  (Google).
- Renaming is offered only where the operator writes the header (Google, NGINX, Envoy); no CDN
  read offers a prefix option.
- Client values: Google overwrites a header of the same name, Cloudflare overwrites
  `X-Forwarded-Proto` but appends to `X-Forwarded-For`, Fastly keeps a client value unless the
  service overwrites it, Envoy removes `x-envoy-internal`. The edge's rule, every `Sp-` header of
  the client removed, is stricter than any of them.

## Design decisions

Each keeps the bounds above: the edge strips every client header of its prefix, values are
validated where they enter, and a name or format change gets a README upgrade note.

### One header per property, as today

What every CDN read does: each value is readable and queryable alone, a bad value loses only
itself, and the upstream needs no parser. The cost stays: 4 to 14 lines per request, names and
separators are 55 to 65 % of the bytes (Overview). No breaking change after the `Sp-Crawler-*`
change, and no release check that vendor, list and type names are RFC 9651 Tokens.

### Per-group enable flags

Like Cloudflare's Managed Transforms and like `fingerprint.*` today: `upstreamHeaders.location`
(country, ASN), `upstreamHeaders.crawler` (`Sp-Crawler-*`) and `upstreamHeaders.admission`
(admission and bypass). The client address, `X-Forwarded-*` and the traffic type are not
switchable. Only the header is switched: the lookup still runs and the request log keeps its
fields. The keys go into a record with a `DEFAULT`; a reload test shows that a switched-off group
is no longer sent while the request log keeps its fields.

Implemented on 2026-11-30 in
[`UpstreamHeadersConfig`](../../src/main/java/org/sensepitch/edge/UpstreamHeadersConfig.java).
Each group is a record with a `disabled` flag, `upstreamHeaders.crawler.disabled: true`, not
`upstreamHeaders.crawler: false`: a setting that is on by default is switched off by a `disabled`
flag in this project, like `metrics.disabled` and `connectionPool.disabled`. The handlers that
set the headers are unchanged, the values stay on the HTTP request of the exchange, where the
request log and the protection read them. Only
[`DownstreamHandler`](../../src/main/java/org/sensepitch/edge/DownstreamHandler.java) leaves them
out: with a group switched off it sends a copy of the HTTP request without the group's headers,
a request with its content in one message passes the content on to the copy; with every group on
the request goes as before, without a copy. A retry on a new connection sends the same copy.
The list of headers to leave out is computed once per configuration by `SiteSelector`, which a
reload rebuilds, so the next request, also on an open connection, gets the new setting. The
description above is the state before.

### On by default as today

Address, traffic type, admission, bypass, country, ASN and crawler are sent; fingerprints stay
opt-in. So every group flag defaults to on and no upstream that reads `Sp-Country` or `Sp-Asn`
breaks.

## Alternatives considered

- One RFC 9651 dictionary for the client properties, e.g. `Sp-Client`, or both forms chosen by a
  setting. For: one field towards Apache's and Tomcat's 100; a standard parser exists in many
  languages. Against: saves only about 7 % of the bytes; one bad value drops the whole field;
  every upstream needs a structured field parser; it is the packed form the antipattern
  describes, made safe only by the standard syntax; a breaking change right after the
  `Sp-Crawler-*` change. Both forms would double what is documented and tested.
- Per-header enable flags, like CloudFront: the finest control, but 16 keys for small savings.
- A configurable prefix instead of the fixed `Sp-`: `StripEdgeHeadersHandler` would strip the
  configured prefix, and a prefix such as `X-` would strip client headers the upstream needs;
  nobody asked for it.
- No configuration, as before: an upstream that does not use the crawler headers could not save
  the 4 lines.
- Like the CDNs, only the address, traffic type and admission by default, country, ASN and
  crawler opt-in: a breaking change for upstreams that read `Sp-Country` or `Sp-Asn`.

Not investigated: replacing `X-Forwarded-For`/`X-Forwarded-Proto` by RFC 7239 `Forwarded`; none
of the products read sends `Forwarded` by default.

## Limitations

- The byte numbers are calculated from example values, not taken from production traffic.
- HAProxy was not read (see above); Fastly geolocation and Cloudflare's handling of a client
  `CF-Connecting-IP` are not documented on the pages read.
- The Jetty default header size and a Go header count limit were not found on the pages read.
- Header parsing cost in the upstream was not measured.

## Planned improvements

None; the group flags and their README section were implemented on 2026-11-30.
