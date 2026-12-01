# A common scratch directory and the automatic refresh of downloaded data

The edge downloads the data it needs from outside itself: the Sensepitch Known Crawlers release,
read by [`ReleasedListsKnownCrawlerIpLookup`](../../src/main/java/org/sensepitch/edge/ReleasedListsKnownCrawlerIpLookup.java)
(see [known-crawlers-draft.md](known-crawlers-draft.md)), and the IPinfo Lite database
(`ipLookup.ipInfoPath`, see [ip-database-volume-draft.md](ip-database-volume-draft.md)). This
document records how, and why the edge does it and not a sidecar. Nothing of it is built yet; the
steps are in `TODO.md`. Written on 2026-12-01; marked as decided are the maintainer's choices,
the rest are proposals for review.

## Purpose and scope

Both data sets change: the crawler lists with the publishers' address ranges, the IP database
daily. Until now an operator had to bring them to the edge's file system, and for Kubernetes an
init container plus a native sidecar was decided on 2026-11-28 (option A of
[ip-database-volume-draft.md](ip-database-volume-draft.md)). Bounds:

- a configured file or directory keeps working, for data downloaded another way;
- the edge never serves from a half written file: a download goes to a temporary file in the same
  directory and is renamed into place, as for any file the edge reads (see the evidence in
  [ip-database-volume-draft.md](ip-database-volume-draft.md)), and
  [`ConfigFileWatcher`](../../src/main/java/org/sensepitch/edge/ConfigFileWatcher.java) reloads it;
- no download on an event loop.

## Design decisions

### The edge downloads, no sidecar

Decided by the maintainer on 2026-12-01, superseding option A of 2026-11-28: no advantage of the
sidecar was seen. Against it: a downloader image to choose, pin and maintain, a chart values block
for it, and a second mechanism, a host timer, for standalone setups. The edge's own download works
the same on Kubernetes and standalone. Accepted with it: the IPinfo token is in the edge process,
and the edge needs egress to the download hosts, the reasons for option A on 2026-11-28.

### One setting, a scratch directory; without it the feature is off

Decided 2026-12-01. One configuration setting names a writable directory, the destination of all
automatic downloads. Unset, nothing is downloaded and nothing changes for existing setups.
Proposal for the key: a top-level `scratchDirectory`. On Kubernetes the chart mounts an
`emptyDir` there.

### A configured path is used as it is

Decided 2026-12-01: specific files stay configurable, for data downloaded another way. A
configured `ipLookup.knownCrawlers.directory` or `ipLookup.ipInfoPath` is read as today and not
downloaded, also when a scratch directory is set; the operator updates it, the watcher reloads it.
Only a source without a configured path is downloaded. Proposal for the details:

- the crawler release into `<scratchDirectory>/known-crawlers/`, the three tier ZIPs, the files
  the edge reads today;
- the IPinfo database to `<scratchDirectory>/ipinfo_lite.mmdb`, when a new `ipLookup.ipInfoToken`
  (`SecretConfig`) is set; without a token, no IP database is downloaded.

### Every 11 hours plus up to one hour, conditional

Decided 2026-12-01: the default interval is 11 hours plus a random 0 to 3 600 seconds per download,
so the instances of a fleet do not download at the same moment. A download is conditional, with
`ETag` (`If-None-Match`) or `If-Modified-Since`, depending on what the source supports. No
additional validation by signature or checksum, see `NOT-YET.md`.

### Start, failures, metrics

Proposals:

- start: a copy already in the scratch directory is used, so a restart needs no network; a
  missing copy is downloaded before the edge serves, and a failed first download fails the start,
  as a missing configured file does today;
- a later failure keeps the active copy, as the crawler release's README asks ("Keep the
  previously loaded lists when a new archive fails to load or validate"); a retry with the existing
  [`Backoff`](../../src/main/java/org/sensepitch/edge/Backoff.java), then the next regular interval;
- each failure is counted per source in a metric, a rare event, see [metrics.md](metrics.md);
- the downloads run on a thread of their own with the JDK HTTP client.

## The sources

Read on 2026-12-01.

**Sensepitch Known Crawlers.** The release
[2026.12.01.19](https://github.com/sensepitch/sensepitch-known-crawlers/releases/tag/2026.12.01.19)
says: "The latest release is also published at stable URLs, for polling with conditional
requests", namely `https://data.sensepitch.org/sensepitch-known-crawlers-<name>.zip` with
`tier1`, `tier2`, `tier3` and `complete`. Of the conditional requests only `If-Modified-Since` is
supported (maintainer, 2026-12-01). The
[README](https://github.com/sensepitch/sensepitch-known-crawlers) and `RELEASE.md` publish no
checksums or signatures for consumers. Releases are started manually; the source data is refreshed
every six hours; "The CDN may serve the previous release until its short cache time expires."

**IPinfo Lite.** From
[the Lite page](https://ipinfo.io/developers/ipinfo-lite-database) and
[the download page](https://ipinfo.io/developers/database-download):

- `https://ipinfo.io/data/ipinfo_lite.mmdb?token=<token>`, the token as a query parameter; the
  answer is a `302` to "a short-lived signed URL on one of our CDN hosts", the client follows it.
  Hosts to reach: `ipinfo.io`, `api.ipinfo.io`, `dl.assets.ipinfo.io`, `dl.ipinfo.io`,
  `storage.googleapis.com`.
- Conditional requests are not documented, to verify. A checksum endpoint per download exists
  (`md5`, `sha1`, `sha256`), whose requests "do not count toward the per-day download cap"; its
  URL for Lite, `https://ipinfo.io/data/ipinfo_lite.mmdb/checksums?token=<token>`, is inferred
  from the documented example, to verify. If IPinfo answers neither validator, the edge may ask
  the checksum first and download only on a change (proposal).
- "We restrict the number of times a database can be downloaded to ten (10) times per day", per
  IP address: about two downloads a day per instance fit, instances behind one NAT address share
  the limit.
- License CC BY-SA 4.0, with attribution ("credit IPinfo as your data source").

## Alternatives considered

- **Init container plus native sidecar** (option A of
  [ip-database-volume-draft.md](ip-database-volume-draft.md), decided 2026-11-28): superseded, see
  "The edge downloads, no sidecar".
- **A host directory filled by a timer, the image, an image volume**: options B to D of the same
  document, not chosen there for the reasons given.

## Limitations

- An edge behind a proxy for egress is not covered.
- Several instances behind one NAT address share IPinfo's download limit.

## Planned improvements

The implementation in `TODO.md` (item 13 and the crawler lists); verifying a download by a
signature or checksum in `NOT-YET.md`.
