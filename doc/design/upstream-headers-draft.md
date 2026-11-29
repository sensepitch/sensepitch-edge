# Headers sent to the upstream (draft)

**Draft, stub, not researched yet.** This is the place for the research of the `TODO.md` entry
"Headers sent to the upstream: research what edge proxies add" under "Ingress, HTTP". It covers
the headers the edge adds to a request before it forwards it, today set by
[`IpTraitsHandler`](../../src/main/java/org/sensepitch/edge/IpTraitsHandler.java),
[`Deflector`](../../src/main/java/org/sensepitch/edge/Deflector.java),
[`DetectCrawler`](../../src/main/java/org/sensepitch/edge/DetectCrawler.java) and the fingerprint
handlers, and stripped from client requests by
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

## Implementations investigated

Not yet.

## Alternatives considered

Not yet.
