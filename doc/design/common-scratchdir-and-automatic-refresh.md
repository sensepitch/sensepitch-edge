# A common scratch directory and the automatic refresh of downloaded data

The edge downloads the data it needs from outside itself: the Sensepitch Known Crawlers release,
read by [`ReleasedListsKnownCrawlerIpLookup`](../../src/main/java/org/sensepitch/edge/ReleasedListsKnownCrawlerIpLookup.java)
(see [known-crawlers-draft.md](known-crawlers-draft.md)), and the IPinfo Lite database
(`ipLookup.ipInfo.path`, see [ip-database-volume-draft.md](ip-database-volume-draft.md)). This
document records how, and why the edge does it and not a sidecar. Written on 2026-12-01; marked
as decided are the maintainer's choices, and the defaults taken when the work was split into steps
on the same day, each with its reason. The downloads are built (steps 13a and 13b of `TODO.md`,
2026-12-02): [`ScratchDownloads`](../../src/main/java/org/sensepitch/edge/ScratchDownloads.java)
schedules them, [`KnownCrawlersDownload`](../../src/main/java/org/sensepitch/edge/KnownCrawlersDownload.java)
and [`IpInfoDownload`](../../src/main/java/org/sensepitch/edge/IpInfoDownload.java) are the
sources, [`DownloadClient`](../../src/main/java/org/sensepitch/edge/DownloadClient.java) bounds a
request, and [`ProxyConfig`](../../src/main/java/org/sensepitch/edge/ProxyConfig.java) derives the
paths. The choices made while building them are proposals for review, see "Proposals of the
implementation".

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

### One setting, a scratch directory, in the `process` block

Decided 2026-12-01. One configuration setting names a writable directory, the destination of all
automatic downloads. On Kubernetes the chart mounts an `emptyDir` there. It serves every
download, not one lookup (decided when splitting).

Decided by the maintainer on 2026-12-02, superseding "unset, nothing is downloaded" and the
top-level key of 2026-12-01:

- the key is `process.scratchDirectory`, in
  [`ProcessConfig`](../../src/main/java/org/sensepitch/edge/ProcessConfig.java), the settings of
  the edge process rather than of its traffic; the shutdown values moved there as well
  (`process.shutdown.*`, a hard break: the old top-level keys are refused). So the top level holds
  only topical blocks, and the next process-wide setting has a place;
- it defaults to `$HOME/.cache/sensepitch` if that is writable or can be created
  ([`ProxyEnvironment`](../../src/main/java/org/sensepitch/edge/ProxyEnvironment.java)); so a
  standalone edge downloads the crawler release without configuration. This changes existing
  setups on such hosts, see the README. The image (uid 65532 without a home) and the chart
  (read-only root file system) have no writable default;
- `process.disableAutomaticDownloads: true` switches the downloads off; an explicit `null` cannot,
  the configuration loader keeps the default for an empty value;
- a failed first download does not fail the start, see "Start, failures, metrics". The test JVMs
  run with an empty `HOME` (`pom.xml`), so no test downloads from the internet.

### A configured path is used as it is

Decided 2026-12-01: specific files stay configurable, for data downloaded another way. A
configured `ipLookup.knownCrawlers.directory` or `ipLookup.ipInfo.path` is read as today and not
downloaded, also when a scratch directory is set; the operator updates it, the watcher reloads it.
Only a source without a configured path is downloaded. Decided when splitting:

- the crawler release into `<scratchDirectory>/known-crawlers/`, the three tier ZIPs, the files
  the edge reads today; `complete` is left out, it repeats the tiers. A scratch directory without
  `ipLookup.knownCrawlers.directory` downloads it: the one setting turns the downloads on, and
  the release needs no credentials. `ipLookup.knownCrawlers.directory` becomes optional when
  a scratch directory is set.
- the IPinfo database to `<scratchDirectory>/ipinfo_lite.mmdb`, when a new `ipLookup.ipInfo.token`
  (`SecretConfig`) is set and `ipLookup.ipInfo.path` is not; without a token, no IP database is
  downloaded, since every download needs an account.

### Every 11 hours plus up to one hour, conditional

Decided 2026-12-01: the default interval is 11 hours plus a random 0 to 3 600 seconds per download,
so the instances of a fleet do not download at the same moment. A download is conditional, with
`ETag` (`If-None-Match`) or `If-Modified-Since`, depending on what the source supports. No
additional validation by signature or checksum, see `NOT-YET.md`.

The interval is measured from the last successful check of a source; the jitter comes from
`RandomNumberProvider`, so a test fixes it. The time of that check survives a restart, see "A
state file per source".

### Conditional requests per source

Decided when splitting, from the sources below:

- **Crawler release:** `If-Modified-Since` with the `Last-Modified` of the copy. The edge sets
  the response's `Last-Modified` as the modification time of the renamed file and reads it from
  there, so the validator survives a restart with a kept scratch directory without the state
  file, which holds only the times of the checks. A `304` changes nothing.
- **IPinfo:** IPinfo documents no validator, but a checksum endpoint whose requests do not count
  toward the download cap. The edge asks
  `https://ipinfo.io/data/ipinfo_lite.mmdb/checksums?token=<token>` first and downloads only when
  its `sha256` differs from the copy's (hashed through `Digests`). The Lite path of that URL is
  inferred from the documented pattern `/data/.../checksums`; when the checksum request fails, the
  edge downloads anyway, so a wrong URL costs one download per interval, within the cap.

### Start, failures, metrics

Decided when splitting, the proposals of 2026-12-01 taken as they were, the start changed by the
maintainer on 2026-12-02:

- start: a copy already in the scratch directory is used, so a restart needs no network. Every
  download is optional and the start does not wait for one (decided 2026-12-02): a missing copy
  is logged as a warning (`Copy missing: <source> in <path>, downloading it automatically`), the
  edge starts without the data, the copy is downloaded at once on the download thread, and
  `/readyz` answers `503 Downloads incomplete: <sources>` until the active state has every
  copy. The same holds for a reload that adds a source. Before, the start downloaded a missing
  copy on its own thread and listened only afterwards, and a failed first download failed the
  start, except for the crawler release in the default directory;
- a missing copy that arrives is read at once: the downloader tells the proxy, which reloads its
  active configuration, so this works also with the configuration from environment variables,
  which has no `ConfigFileWatcher` (decided 2026-12-02);
- a later failure keeps the active copy, as the crawler release's README asks ("Keep the
  previously loaded lists when a new archive fails to load or validate"); a retry with the existing
  [`Backoff`](../../src/main/java/org/sensepitch/edge/Backoff.java), from 60 seconds up to one
  hour, at most three retries, then the next regular interval: three retries in each of two
  intervals a day stay within IPinfo's ten downloads;
- a downloaded file that the edge rejects (a broken zip, an unreadable database) counts as a
  failure and is not renamed into place, so the active copy stays;
- each failure is counted in `sensepitch_download_failures_total{source}`, `source` being
  `known_crawlers` or `ipinfo`: a series per configured source, created when it is scheduled, a
  rare event, see [metrics.md](metrics.md); each
  failure is logged once with the source and the HTTP status or exception class, never the URL
  with the token;
- the downloads run on one daemon thread of their own with the JDK HTTP client, which follows
  redirects (`Redirect.NORMAL`, needed for IPinfo's `302`), so no event loop waits; the rename
  into place is noticed by `ConfigFileWatcher`, which reloads as for any configured file.

Which downloads may be missing, as built on 2026-12-02, the same for every source (IPinfo with a
token, the crawler release in a configured or the default scratch directory):

| No copy, first download fails | Refresh fails later |
|---|---|
| edge serves without the data, warning, not ready; downloaded at once in the background, retried after the first retry delay, then at the cap of the backoff until the copy arrives, which is read at once | active copy stays, retried |

### Proposals of the implementation

Made on 2026-12-02 while building steps 13a and 13b, for the maintainer's review:

- **Paths derived into the built record.** `ProxyConfig.Builder` sets
  `ipLookup.knownCrawlers.directory` and `ipLookup.ipInfo.path` from `process.scratchDirectory`, as
  `AGENTS.md` asks of derived values: the IP lookup reads a downloaded copy like a configured
  file, and the dumped configuration loads to an equal record. Consequently a directory equal to
  the derived one counts as downloaded, also when configured by hand.
- **A token that downloads nothing is rejected:** `ipLookup.ipInfo.token` without a scratch
  directory or with downloads disabled, or with a `path` other than the derived one, so the
  operator does not believe the database is refreshed.
- **The sources follow the applied configuration.** A reload may add, remove or change a source
  (e.g. a rotated token file, which is recorded and so reloads); an equal source keeps its
  schedule. A source added without a copy is applied without the data and downloaded in the
  background, the same rule as at the start.
- **Every download runs on the download thread,** also that of a missing copy, so neither the
  start nor a reload (configuration watcher, admin endpoint) waits for the network, and no lock
  is needed between two downloading threads. Before 2026-12-02 a missing copy was downloaded on
  the calling thread, which delayed the listening by the seconds of the downloads (seen on a
  host with an empty scratch directory: 4 s) and held the proxy's lock during a reload.
- **The state decides what is missing, not the download.** `Proxy` passes the sources without a
  copy to `EdgeState.build`, which leaves their data out and records them for the readiness. A
  downloaded copy is "a source of `ScratchDownloads.sources`", the rule that decides what is
  downloaded, so the special case of the default directory is gone. The warning comes from
  `ScratchDownloads` when it schedules the download, once per source, not from each state
  build.
- **A missing copy keeps retrying at the cap of the backoff,** once an hour, not after three
  retries at the regular interval: the edge is not ready without it. That is at most about 24
  attempts a day; a refused IPinfo request is assumed not to count toward its cap, not verified.
- **The proxy reloads itself when a missing copy arrives,** through a listener of
  `ScratchDownloads` called on the download thread with no lock of its own held. With a
  configuration file the watcher reloads too, a second reload without changes.
- **Each request with its complete response is bounded by 10 minutes**
  (`ScratchDownloads.DOWNLOAD_TIMEOUT`): the timeout of the JDK `HttpRequest` ends with the
  headers, a stalled body would hold the download thread for good.
- **A crawler release is renamed into place complete or not at all.** The tiers are downloaded
  into temporary files one after the other, a failed tier ends the attempt, and only when all
  succeeded are the new ones renamed into place. So a failed first download leaves no zip, and
  the rule of the table above holds (renaming each tier at once let a configured directory start
  with tier 1 alone), and a refresh never mixes tiers of two releases. The retry asks again for
  all, the current ones answer `304`.
- **A failed checksum request is logged, not counted,** each time; it is not a failed download,
  and the database is downloaded anyway.
- **The HTTP client is created with the first download,** so an edge without a scratch directory
  starts no client thread.

Made on 2026-12-02 after the maintainer found no trace of a successful refresh in the log, for
review:

- **A success is visible, in the log and in two gauges.** Before, only failures were logged and
  counted; a new copy showed only as a reload with `Configuration reloaded, no changes`. A new
  copy is logged at `INFO`, a current one (`304`, matching checksum) at `DEBUG`, and the first
  refresh of a source at `INFO` when it is scheduled. The success lines are process level
  events, a few a day, so `INFO` keeps to the levels of `ProxyLogger`.
- **Two time stamps, the last check and the last update.**
  `sensepitch_download_last_check_timestamp_seconds{source}` is set by every successful attempt,
  so an alert on its age finds a refresh that stopped or keeps failing, which the failure counter
  shows only as a rate. `sensepitch_download_last_update_timestamp_seconds{source}` is set only
  by a new copy and shows how old the data in use is. A failure sets neither. Neither series
  exists before the first success: a `0` would read as a time stamp. The time comes from a
  `Clock` passed to `ScratchDownloads`, so the tests read it from the simulated clock.

### A state file per source

Decided by the maintainer on 2026-12-02, replacing "the first refresh comes within the jitter, up
to one hour after the start", which held because the time of the last attempt was not stored.
Without it the gauges above were absent after a restart until the first success, and never
appeared while the refresh kept failing, so an alert on their age could not fire.

- **One file per source,** `<scratchDirectory>/<source>.state.json`
  ([`DownloadState`](../../src/main/java/org/sensepitch/edge/DownloadState.java)), with the
  ISO-8601 times of the last check and the last update, readable by an operator. Per source, so
  no entries are merged and each source carries its path. It lies outside `known-crawlers/` and
  is neither a zip nor a database, so `ConfigFiles` records no fingerprint of it and a write does
  not reload.
- **Written after every successful attempt,** to a temporary file renamed into place; a failed
  write is logged, the download counts as a success.
- **Read when a source is first scheduled,** only with a copy in place: the gauges are set from
  it, and the first refresh comes the interval plus the jitter after the stored check. Overdue,
  without a state or with an unreadable one (logged), it comes within the jitter, as before; a
  check in the future waits at most the regular delay. An edge restarted often keeps its
  schedule instead of checking within an hour of every start.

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
- Conditional requests are not documented: read again on 2026-12-01, neither page mentions
  `ETag`, `Last-Modified`, `If-None-Match` or `If-Modified-Since`. A checksum endpoint per
  download exists (`md5`, `sha1`, `sha256`): "The `/data/.../checksums` endpoint is
  access-controlled the same way as downloads", and its requests "do not count toward the
  per-day download cap (e.g. 10/day)". The documented example is
  `https://ipinfo.io/data/free/country.csv.gz/checksums?token=$TOKEN`; the URL for Lite,
  `https://ipinfo.io/data/ipinfo_lite.mmdb/checksums?token=<token>`, is inferred from it, not
  documented. The Lite page names no checksums and no update schedule ("Last Updated: Nov 30,
  2026" on 2026-12-01).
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
- The new tiers of a crawler release are renamed one after the other, not in one atomic step: a
  reload between the renames reads tiers of the old and the new release for a moment, each zip
  complete on its own. An atomic swap would need a versioned directory and a symbolic link.
- With the configuration from environment variables there is no `ConfigFileWatcher`: a refreshed
  copy of a source the active state has is read at the next start; only a missing copy that
  arrives is read at once.
- `/readyz` gates the traffic only with `admin` configured; without it the edge serves without
  the missing data and nothing waits for it.
- Right after a first start with an empty scratch directory the edge serves for a few seconds
  without the data; with `admin` it is not ready during that time. A shutdown is not delayed by
  a download, it interrupts it.
- Several instances behind one NAT address share IPinfo's download limit.

- The IPinfo checksum URL for Lite is inferred and untested, CI has no IPinfo token; the first
  operator with a token sees in the log whether the checksum request fails.

## Planned improvements

Steps 1 and 2 are built (13a and 13b in `TODO.md`), the third is open:

3. The chart mounts an `emptyDir` as `process.scratchDirectory` and passes the IPinfo token from a
   Secret; the kind deployment test checks that the edge downloads the crawler release through
   the pod's egress (IPinfo needs a token, which CI does not have).

Verifying a download by a signature or checksum is in `NOT-YET.md`.
