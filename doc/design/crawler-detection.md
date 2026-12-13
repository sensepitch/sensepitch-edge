# Crawler detection

The edge lets known crawlers bypass the protection by two kinds of evidence: the client address,
on a list of the [Sensepitch Known Crawlers](https://github.com/sensepitch/sensepitch-known-crawlers)
release, and the `User-Agent`, matched against the entries of the built-in list
[`crawlers/`](../../src/main/resources/crawlers/) and an optional list of the operator.
[`ReleasedListsKnownCrawlerIpLookup`](../../src/main/java/org/sensepitch/edge/ReleasedListsKnownCrawlerIpLookup.java),
an implementation of
[`KnownCrawlerIpLookup`](../../src/main/java/org/sensepitch/edge/KnownCrawlerIpLookup.java),
reads the release; configured with `ipLookup.knownCrawlers`
([`KnownCrawlersConfig`](../../src/main/java/org/sensepitch/edge/KnownCrawlersConfig.java)) the
IP lookup reports the most relevant matching list.
[`DetectCrawler`](../../src/main/java/org/sensepitch/edge/DetectCrawler.java), configured with
[`DetectCrawlerConfig`](../../src/main/java/org/sensepitch/edge/DetectCrawlerConfig.java), reads
the `User-Agent` entries ([`CrawlerAgent`](../../src/main/java/org/sensepitch/edge/CrawlerAgent.java)),
checks the address before the `User-Agent` and decides whether the crawler is admitted. This
document records why it is built this way. Until 2026-12-07 it covered only the IP lists, as
`known-crawlers-draft.md`.

## Purpose and scope

A crawler that is wanted, e.g. a search engine or a link preview, must reach the site without
solving the challenge, and anyone else must not pass as one.

- The IP lists embedded in the JAR (`src/main/resources/crawler-ips/`), removed on 2026-11-28,
  went stale between edge releases and had only a few vendors. The release has many vendors, a
  tier per list (how trustworthy the list is, 1 the most) and tags (e.g.
  `search-engine-crawler`, `ai-training-crawler`), updated independently of the edge.
- Anyone can send a crawler's `User-Agent`, so it is the weaker evidence: the built-in list keeps
  only the crawlers the release does not cover, and a `User-Agent` entry is admitted by the same
  policy as a list, see "One model for address and User-Agent matches".
- The operator states one policy, `admittedTierLevel` and `excludeTypes`, and sees in the
  headers, the request log and one counter which crawler decided and how it matched.
- A breaking change is allowed, see "Operator-visible changes".
- The release format is described in the release's README; the fixture in
  [`src/test/resources/sensepitch-known-crawlers/`](../../src/test/resources/sensepitch-known-crawlers/README.md)
  holds tier zips in that format, and its `expectations.json` is the test oracle for the
  matching.

## Design decisions

The decisions on the IP lists were made from 2026-11-27 to 2026-12-01, those on the `User-Agent`
entries on 2026-12-07; each section gives its date where it differs.

### Configuration: the directory with the lookup, the admission with the crawler detection

- The directory of the zip files in the local file system, `ipLookup.knownCrawlers.directory`,
  because the IP traits, the known crawler among them, are only looked up with `ipLookup`
  configured. Not set: no IP crawler detection, one `WARNING` at startup; the User-Agent list
  still applies. Implemented: without the key the IP lookup uses `KnownCrawlerIpLookup.EMPTY`; the
  warning is not repeated on a reload that stays without the key.
- The admission is configured in `detectCrawler` of the protection (decided 2026-11-29), where
  it is applied, see "The lookup reports, the crawler detection admits":
  - `admittedTierLevel`, default `1`: lists of tier 1 up to this level are admitted as crawlers.
  - `excludeTypes`: types (the `tags` of the release); a list with any of them is not admitted.

  The deflector has one crawler detection (fixed 2026-11-29): `deflector.detectCrawler`, or
  `deflector.bypass.detectCrawler` with a `bypass` block, never both; before, a `bypass` block
  added a second one with the defaults, which admitted every tier 1 list whatever the policy said.

  Before, both keys were in `ipLookup.knownCrawlers`. A change of the admission no longer reads
  the zips again: `EdgeState` keeps the IP lookup while `ipLookup` is unchanged.

### A configured but unusable directory refuses the start

A configured directory that is missing, empty or holds a broken zip, or a zip with an unknown
`meta.json` `version`, is a configuration error, like a missing certificate: the edge does not
start (decided 2026-11-28). An operator who configures the lists relies on them; starting without
them would silently send crawlers to the challenge. A reload with such a directory keeps the
previous lists and counts the rejection, as a reload does for other files.

### Not admitted is not invisible

The headers and the request log name the most relevant list whether it is admitted or not, and
`sensepitch_crawler_requests_total` counts it with `admitted`, see "A crawler counter with the
deciding match". A `User-Agent` entry that lets the request through is named instead, see "One
model for address and User-Agent matches".

### Several matches: the most relevant list alone decides

Lists overlap. The lookup returns each list once in fixture order (tier, vendor, list name),
[`IpTraits`](../../src/main/java/org/sensepitch/edge/IpTraits.java) keeps only the first, the
most relevant one (decided 2026-11-29). If it is not admitted, the address gets no IP bypass,
even if a less relevant list would be admitted. What is reported is what was decided on, one
list, so an operator reading the log needs no rule to find the deciding list among several.

The previous step reported every match, each with its admission decision, in one nested,
form-encoded `crawler` value of `Sp-Ip-Traits`, and let the first admitted one decide: hard to
read and to query, and the lookup result carried a decision of the protection.

### The lookup reports, the crawler detection admits

`IpTraits` is only the result of the lookup. The admission, tier and types against the
configuration, is decided after it, in
[`DetectCrawler`](../../src/main/java/org/sensepitch/edge/DetectCrawler.java), which owns the
bypass anyway. It reads the traits from the connection (`IpTraitsHandler.ipTraits(Channel)`),
never from a request header, so a client cannot fake them, and needs no second lookup.

### Separate headers and log fields instead of a traits header

Each property of the list is its own upstream header (`Sp-Crawler-Vendor`, `-List`, `-Tier`,
`-Types`, since 2026-12-07 `-Match`) and its own request log field (`sensepitch.crawler.*`),
decided 2026-11-29. A query
selects on `sensepitch.crawler.vendor` directly, an upstream reads a header without a parser,
and no escaping is needed: the names are checked when the release is read (visible ASCII without
whitespace, `,` or `/`, the separator of vendor and list name in the plain text request log),
so a bad release is refused at load. The types use the list syntax of HTTP headers, comma
separated. `Sp-Ip-Traits` and `sensepitch.ip_traits` are removed; country and ASN had their own
headers and fields already. Custom IP labels, which only that header
carried, are removed with it: no collector set one. A client sending `Sp-Ip-Traits` is still
stripped of it, like of every `Sp-` header, so an upstream that was not migrated cannot be
fooled.

### An IP match wins over a User-Agent match

When the User-Agent and the address both match, the bypass reason is `crawler-ip-match` (decided
2026-11-28): the address is the stronger evidence, a User-Agent can be set by anyone. Before,
`DetectCrawler.allowBypass` checked the User-Agent first and recorded `crawler-agent-match`; it
now checks the address first.

### No User-Agent, no bypass

`DetectCrawler.allowBypass` returns before the address check when the request has no
`User-Agent`, so a listed crawler address without one is not admitted. Kept as intended
(decided 2026-11-28): real crawlers send a User-Agent, a request without one is suspicious. The
class doc of `DetectCrawler` says so.

### User-Agent entries of crawlers in the release are removed

Decided on 2026-12-07: a crawler on a list of the release, whatever its tier, is no longer in the
built-in User-Agent list. Anyone can send a crawler's User-Agent, so a row for a crawler with
published addresses only opens the protection to whoever copies it; it also bypassed
`excludeTypes` and `admittedTierLevel`, e.g. GPTBot (`ai-training-crawler`) was let through by
its User-Agent when the operator excluded the type. The release has no User-Agents, so the rows
were matched to the lists by vendor and bot name, checked against release
[2026.12.07.01](https://github.com/sensepitch/sensepitch-known-crawlers/releases/tag/2026.12.07.01):

| Removed row | List (tier) |
|---|---|
| Googlebot (with the fragment `+http://www.google.com/bot.html`) | `google/common-crawlers` (1) |
| bingbot (with its fragment) | `microsoft/bingbot` (1) |
| Applebot | `apple/applebot` (1) |
| ChatGPT-User (with its fragment) | `openai/chatgpt-user` (1) |
| OAI-SearchBot | `openai/oai-searchbot` (1) |
| ClaudeBot | `anthropic/bots` (1) |
| PerplexityBot | `perplexity/perplexitybot` (1) |
| AhrefsBot | `ahrefs/crawler` (2) |
| Barkrowler | `babbar/barkrowler` (2) |
| GeedoProductSearch | `geedo/product-finder` (2) |
| GPTBot (with its fragment) | `openai/gptbot` (3) |
| CensysInspect | `censys/scanner` (3) |
| Bytespider, removed on 2026-12-09 | `bytedance/bytespider` (3), in release [2026.12.08.18](https://github.com/sensepitch/sensepitch-known-crawlers/releases/tag/2026.12.08.18) |

SemrushBot stays: the release has only `semrush/siteauditbot`, a different bot. The other rows
are of vendors not in the release. The spreadsheet `crawlers.ods`, from which the TSV was
exported, is removed. The rows were TSV rows then; the list is now one file per entry, see the
next section.

Consequence: with the default `admittedTierLevel` of 1, the tier 2 and 3 crawlers above get the
challenge, and without the release (no scratch directory, downloads disabled, the first download
not yet done) all of them do. A crawler added to the release later is removed from the list the
same way.

### One YAML file per User-Agent entry, `<operator>/<bot>.yaml`

Decided on 2026-12-07: the built-in list
[`src/main/resources/crawlers/`](../../src/main/resources/crawlers/) has one file per entry,
read into [`CrawlerAgent`](../../src/main/java/org/sensepitch/edge/CrawlerAgent.java), in the
layout of the release's registry (`registry/<vendor>/<listname>.yaml`). It replaces
`crawlers.tsv`, where most rows had no organization and the columns were mostly empty. A file
states its crawler operator by its directory, so the list can be compared with the release by
vendor; an entry is added, removed or reviewed as one file. The category column became `types`,
see the next section. The ASN of the Meta rows, which no code read, became a comment, and then
`require_asn`, see below.

The directory is the crawler operator (decided 2026-12-07, see the [glossary](../glossary.md)):
the party responsible for the client that sends the request, not the brand or project the
`User-Agent` names. So Twitterbot is under `x`, YaK of Linkfluence under `meltwater` and the
OpenINTEL crawler under `utwente`; the ownership was taken from memory, not verified. The
WhatsApp app fetches a link preview from the user's device, so its crawler operator is the user,
`user/whatsapp` with `types: [user-triggered-client]`, not Meta. A pseudo name with an
underscore, like the pseudo host names, was considered for `user` and not taken: a crawler
operator is named by whoever writes the list, not by the client, so a collision cannot be
forced, and `user` reads better in headers and metrics.

The operator's own list, `detectCrawler.crawlerDirectory`, has the same layout and replaces
`detectCrawler.crawlerTsv`, so there is one format and one reader. A file at another place, or not
ending in `.yaml`, refuses the list instead of being ignored, and unknown keys are rejected: a
typo in an entry does not silently disable it.

The built-in list is a resource directory. A class path resource directory cannot be listed
through the class loader, so it is read from the code source of `DetectCrawler`: the class
directory in a build, the JAR, opened with `FileSystems.newFileSystem(Path)`, when deployed. That
variant registers no file system, so `DetectCrawler`s built at the same time, on a reload or for
several deflectors, do not collide. Opening the fat JAR reads its central directory once per
construction; not measured, inferred to be small next to building the rest of the configuration.

### One model for address and User-Agent matches

Decided on 2026-12-07. A `User-Agent` entry has a `tier` and `types` like a list of the release
and becomes a [`KnownCrawler`](../../src/main/java/org/sensepitch/edge/KnownCrawler.java), its
crawler operator the vendor, its bot the list name. The same admission rule applies,
`admittedTierLevel` and `excludeTypes`, so the operator states one policy for both kinds of
evidence; before, a listed `User-Agent` bypassed whatever the policy said, e.g. Bytespider with
`ai-training-crawler` excluded. The headers, the log fields and
`sensepitch_crawler_requests_total` describe one crawler per request, the deciding one, with how
it was recognized in a new `match` value
([`CrawlerMatch`](../../src/main/java/org/sensepitch/edge/CrawlerMatch.java)): `ip`,
`ua-exact`, `ua-prefix`, `ua-fragment`, `ua-regexp`. Before, a `User-Agent` bypass recorded only
its reason, not which entry, and was not counted.

- **Which crawler is reported**: an admitted list of the address; else the first matching entry
  if it is admitted, replacing the list of the address that is not; with nothing admitted the
  list of the address, or the matched entry if the address matches no list. As for the lists of
  an address, the first match alone decides, so what is reported is what was decided on.
- **Ways to match and their order**: exact, prefix, fragment, regexp (maintainer's order). Exact
  is one map lookup; prefixes use [`PrefixTree`](../../src/main/java/org/sensepitch/edge/PrefixTree.java),
  the longest prefix wins; fragments are only tried if the `User-Agent` contains `http`; regexps
  last, the only scan that runs for every browser. The built-in regexp of `user/whatsapp-ios`
  is anchored with `^ShareExtension/`, so a browser fails at the first character; the WhatsApp
  iOS share extension sends a `User-Agent` with a build number and no other mark. The one of
  `yandex/yandexmobilebot` starts with the literal `(compatible; YandexMobileBot/`, so
  `Pattern` searches it with Boyer-Moore (`BnM` in `java.util.regex.Pattern` of JDK 25, read in
  the source, not measured); the bot appends its name to an iPhone `User-Agent`, so the start
  cannot be anchored. Fragments and
  regexps of several entries are tried in `KnownCrawler.ORDER`, so the result does not depend on
  the order of the directory listing. Two entries with the same value for the same way are
  refused, they could not be told apart.
- **Carrier**: the request headers, as for the list of the address: `IpTraitsHandler` sets them
  with `Sp-Crawler-Match: ip`, `DetectCrawler` replaces them through the same writer, and
  `DeflectorHandler` counts from them. A client cannot send them, every `Sp-` header is stripped.
  The counter reads back the tier and the types as strings; their values come from the loaded
  lists and entries, so the cardinality stays bounded by them.
- **Built-in tiers**, proposed by the agent for review: 1 for link previews (the Slack link
  preview and image proxy among them), the large search engines and price comparison; 2 for SEO
  tools, Meta's crawlers other than the link preview, search engines outside our market (PetalBot,
  Baiduspider) and AI search (ExaSearchBot); 3 for small or data harvesting bots and for fetchers
  any customer of a platform can direct (Shopify Cloudsurf, the Cloudflare Browser Run crawler). Types use the release vocabulary, except
  `user-triggered-client` (maintainer's choice) and `price-comparison`, which the release lacks.
- **Own entries replace built-in ones** of the same crawler operator and bot, so an operator can
  change the tier of one built-in entry without copying the whole list.

### Entries record their documentation and other verification

An entry links the operator's documentation in `info_url`
and records in `verification` how else the operator lets a site verify its crawler:
`reverse_dns` (the host name suffixes of forward-confirmed reverse DNS), `web_bot_auth` (the
`Signature-Agent` origin, the keys below it) and `header` (an ident arranged with the operator,
MJ12bot's `CRAWLER-IDENT`), see
[`CrawlerVerification`](../../src/main/java/org/sensepitch/edge/CrawlerVerification.java). The
`User-Agent` is the weakest evidence, so the next step is to verify a match by these; with the
details in the entry that needs no new research. Nothing evaluates them yet. The keys are snake
case like `info_url` and `download_url` of the release registry. The values are checked when the
entry is read, so an entry with an unusable value is refused, not silently unverifiable. A
crawler with a public IP list gets no `ip_list` flag: it belongs in the release.

### An entry can require the ASN of the client address

Decided on 2026-12-12: an entry may have `require_asn`, see
[`CrawlerAgent`](../../src/main/java/org/sensepitch/edge/CrawlerAgent.java); it matches only if
the ASN of the client address equals it. Meta publishes no IP addresses, but its crawlers come
from its own autonomous system, AS32934; so a forged Meta `User-Agent` from elsewhere is no
longer let through as tier 1 `meta/facebookexternalhit`. Unlike `verification` it is evaluated,
so it is a key of its own, not part of `verification`. The ASN comes from the connection like
the address crawler, [`IpTraits`](../../src/main/java/org/sensepitch/edge/IpTraits.java), so it
costs no lookup.

- An unknown ASN, without an ASN database or for an address the lookup does not know, does not
  match (decided 2026-12-12): the requirement fails closed, as a forged `User-Agent` cannot be
  told apart then.
- Proposed, for review: an entry whose ASN does not match is passed over as if it did not exist, and the search goes
  on with the next way to match, so the crawler headers name no Meta crawler for such a
  request. Of several prefixes only the longest is looked up, a shorter one of another entry is
  not tried; no built-in entries overlap that way.
- Proposed, for review: one ASN per entry, an operator with several needs one entry per ASN with different matching
  values, or a list later, when an entry needs it.

### Crawlers without published IP

We did a review of significant crawlers that have no published IP (tech#1049). Their documentation was read on 2026-12-09 by web fetch;
the entries take their `User-Agent`s, `info_url` and `verification` from it, except where noted.

Not read: the PetalBot and Instapaper pages are rendered by
JavaScript, moz.com refused the fetch, see `OPEN.md`.

#### Verifiable by reverse DNS or Web Bot Auth

A `User-Agent` match of these can be confirmed once `verification` is evaluated, see `NOT-YET.md`.

- Forward-confirmed reverse DNS:
  - `yandex/yandexbot`, and `yandex/yandexmobilebot`, new: `yandex.ru`, `yandex.net`,
    `yandex.com`. The mobile robot appends `(compatible; YandexMobileBot/3.0;
    +http://yandex.com/bots)` to an iPhone `User-Agent` and is matched by a regexp. The other
    Yandex robots (images, news, favicons, …), which send `+http://yandex.com/bots` as well, and
    the `MirrorDetector` variant of YandexBot have no entry.
  - `pinterest/pinterestbot`: `pinterest.com`, `pinterestcrawler.com`. Pinterest publishes only
    its US range and recommends reverse DNS instead. The new fragment matches the `https` URL that
    its documentation now gives in all three `User-Agent`s.
  - `baidu/baiduspider`, new: `baidu.com`, `baidu.jp`. The documentation names only the token
    `Baiduspider`; the fragment `+http://www.baidu.com/search/spider.html` is inferred from
    memory, not verified.
  - `huawei/petalbot`: reverse DNS according to the review, the suffixes are not recorded yet.
- Web Bot Auth:
  - `exa/exasearchbot`, new: `https://crawler.exa.ai`.
  - `shopify/cloudsurf`, new: `https://cloudsurf.shopify.io`. Not every request is signed.
  - `cloudflare/browser-rendering-crawler`, new:
    `https://web-bot-auth.cloudflare-browser-rendering-085.workers.dev`.
  - ChatGPT agent, no entry: it sends a browser `User-Agent`, so only its signature
    (`Signature-Agent: "https://chatgpt.com"`) can recognize it.

#### User-Agent only

Anyone can send these `User-Agent`s; the tier is the only safeguard.

- `slack/slackbot-linkexpanding`, `slack/slack-imgproxy`, `slack/slackbot`, new. They share
  the URL `+https://api.slack.com/robots`, and two entries cannot have the same fragment, so they
  match by prefix.
- Meta: `meta/facebookexternalhit`, `meta/meta-externalagent`, and new
  `meta/meta-externalfetcher`, `meta/meta-webindexer`, `meta/meta-externalads`. The
  documentation says to allow-list the `User-Agent` or "the IP addresses (more secure)", but
  publishes none. Since 2026-12-12 they require AS32934, see above. The documentation (read
  2026-12-12, `https://developers.facebook.com/docs/sharing/webmasters/web-crawlers/`) gives two
  forms of each `User-Agent`, with and without the URL, and the URL of the `meta-*` crawlers is
  relative, without `http`; so all match by prefix, e.g. `facebookexternalhit/`.
  `meta/facebookcatalog`, new, matches `facebookcatalog/`: the `User-Agent` is from memory, no
  Meta page read states it, the catalog documentation names no crawler.
- `echobox/echoboxbot`, new. Requests it sends with the `User-Agent` of facebookexternalhit or
  Twitterbot carry its own in `X-Requested-By`; with the former they come from outside AS32934
  and match no entry.
- `moz/dotbot`, `semrush/semrushbot`. Semrush says it does "not use any consecutive IP blocks".
  Its documentation names its other bots only by robots.txt tokens (`SemrushBot-BA`, `-SI`,
  `-OCOB`, …), not by `User-Agent`, so they have no entry.
- `majestic/mj12bot`. Its `verification` records the `CRAWLER-IDENT` header, which carries an
  ident that has to be arranged with Majestic for each site, so it is no general check.
- Instapaper: user agent only according to the review. There is no entry yet, because its
  `User-Agent` could not be read.

#### No detection mechanism

These have no entry: there is no distinct `User-Agent` and no other way to recognize them.

- Brave: it "does not advertise a differentiated user agent".
- Grok Bot: its IP ranges are given only on request, and it may use the user's desktop address.
- Cognipeer, Epochal: nothing documented.
- Retool: not a crawler. Its published IPs are those of its connections to data sources.

### Review of the older entries

The entries from before 2026-12-09 were checked against their operator's documentation on
2026-12-09, by web fetch.

- Publish IP lists, so they are candidates for the release, which would then remove their entry:
  Seznam (`https://search.seznam.cz/ipranges/seznambot.json`), Sansec
  (`https://api.sansec.io/downloads/monitor-ips.txt`), idealo and MetaJob (three addresses on
  its page, "can change over time"). OpenINTEL gives its addresses only on request. idealo's
  page (read again 2026-12-12) lists addresses only for `pricevalidator` and `badgechecker`, all
  in AWS Frankfurt by their prefixes (not checked against AWS's list); the other two bots stay
  `User-Agent` entries.
- Reverse DNS: `seznam/seznambot` (`seznam.cz`), `sansec/security-monitor` (`sansec.io`),
  `majestic/ort` (`openrobotstxt.org`).
- ORT is a project of Majestic ("The OpenRobotsTXT project is led by Majestic"), which archives
  robots.txt files, so its entry moved from `ortc/ort` to `majestic/ort`, with the type
  `dataset-crawler`.
- The other bots on the pages of Geizhals and idealo got entries: `geizhals/linkcheckerbot`,
  `geizhals/pixbot` (product images, two `User-Agent`s, so a prefix), `idealo/inventoryanalyser`,
  `idealo/inventory-image-downloader` and `idealo/badgechecker`. The image downloaders are tier
  2, the others tier 1 like the bots of their operator already listed.
- Two more image downloaders of price comparison, added 2026-12-12 after their requests for
  product images were challenged, both tier 2 and `price-comparison` (maintainer's choice for
  Channable):
  - `guenstiger/bot`: the `User-Agent` `Mozilla/5.0 (compatible; BOT guenstiger.de)` is taken
    from the request log of 2026-12-11, a request from AWS (AS16509). No documentation was found
    by web search, so it has no `info_url`; one request is too little to require the ASN.
  - `channable/image-downloader`: Channable's help center page on IP addresses and user agents
    gives `www.channable.com (image-downloader)`. The image downloader "can use different IP
    addresses"; the 28 addresses on the page are for imports, a candidate for the release.
- The `User-Agent`s of SeznamBot, GrabberBot, idealo's Price Validator, Sansec and ORT are
  current. MetaJob documents only its robots.txt token, OpenINTEL no `User-Agent` at all, so
  theirs are not confirmed.
- No documentation read, so no `info_url` or an unconfirmed one:
  - BLEXBot: the help page answers automated requests with 403, as for the other SE Ranking
    pages in the review of the release.
  - Owler: the page, now `openwebindex.eu/docs/owler`, is rendered by JavaScript.
  - trendictionbot: `trendiction.de` and `trendiction.com` present a certificate of
    `*.talkwalker.com`, so the documentation could not be read; no `info_url`.
  - Adbeat: `adbeat.com/policy` is gone (404); no `info_url`.
  - YaK: `linkfluence.com` redirects to a Meltwater product page that does not mention it; no
    `info_url`.
  - Twitterbot: the X developer documentation answers with 402; no `info_url`.
  - WhatsApp, both entries: no official page documents these `User-Agent`s; no `info_url`.

### Updates by the file watcher

The directory is watched by
[`ConfigFileWatcher`](../../src/main/java/org/sensepitch/edge/ConfigFileWatcher.java): a zip
renamed into place reloads the lists. The tier is taken from `meta.json`.

Implemented: `ConfigFiles.list` records the zips as one listing, `<directory>/*.zip`, whose
fingerprint covers the names of the zips and the fingerprint of each. A zip added, removed or
replaced changes it, a download under a temporary name does not, so the watcher reloads once per
rename, and the IP lookup is rebuilt because its files changed. A rejected read counts in
`sensepitch_known_crawlers_rejected_total`; the reload is tried again when the directory changes
again. A directory created after a rejected reload is not noticed, as for other files in a
missing directory; `POST /reload` picks it up.

### Delivery as for the IP database

The edge downloads the release itself into its scratch directory, together with the IP database,
decided 2026-12-01, see
[common-scratchdir-and-automatic-refresh.md](common-scratchdir-and-automatic-refresh.md). A
configured directory is read as before, for zips delivered another way. Before, the zips were to
reach the edge the way the IP database did, an init container and a sidecar.

### A crawler counter with the deciding match

A new counter `sensepitch_crawler_requests_total{ingress,vendor,tier,tag,admitted}` (decided
2026-11-28), one increment per tag of the deciding match of a request. No existing metric fits:
`sensepitch_ingress_request_flavor_count_total` is about traffic in general, and
`sensepitch_deflector_requests_total{outcome="bypassed"}` misses the matches that are not
admitted. `vendor`, `tier` and `tag` come from the loaded lists, not from the request, so the
cardinality is bounded by the release.

The numbers of the current release, read on 2026-11-29: the release
[2026.11.26.19](https://github.com/sensepitch/sensepitch-known-crawlers/releases/tag/2026.11.26.19)
(26 Nov) is a "Snapshot of 48 crawler and service IP lists, packaged as three tier ZIPs"; its
[`registry`](https://github.com/sensepitch/sensepitch-known-crawlers/tree/main/registry) has 30
vendor directories, and
[`registry/types.yaml`](https://raw.githubusercontent.com/sensepitch/sensepitch-known-crawlers/main/registry/types.yaml)
defines 18 types; the [README](https://github.com/sensepitch/sensepitch-known-crawlers) says
"about 50 feeds from 30 publishers". A list has one vendor and one tier, so the series of one
ingress are at most 2 (`admitted`) times the number of pairs of a list and one of its types. The
types per list were not counted; as an upper bound, with every list carrying all 18 types, that
is 48 × 18 × 2 = 1728 series per ingress. In practice a list has few types (one to three in the
fixture) and is mostly seen with one `admitted` value, so the real number is far lower.

Implemented (2026-11-29): `DeflectorHandler` counts every request that reaches the deflector from
an address with a known crawler, once, with the list of the connection; one increment per type, a
list without types with `tag="none"`. `admitted` is `true` only for a bypass with reason
`crawler-ip-match`; a request let through by an admission cookie, a listed `User-Agent` or a
configured bypass counts as `false`. Since 2026-12-07 it counts the deciding crawler, a list or
a `User-Agent` entry, with the label `match`, see "One model for address and User-Agent
matches"; the built-in entries add at most 40 vendor and list pairs to the bound above.

## Operator-visible changes

- The embedded lists are gone: without a configured directory there is no IP crawler detection
  (implemented, with a migration note in the README section "Crawler IP lists").
- `Sp-Ip-Traits` and `sensepitch.ip_traits` are replaced by the `Sp-Crawler-*` headers and the
  `sensepitch.crawler.*` fields, which name the most relevant list, admitted or not.
- `admittedTierLevel` and `excludeTypes` move from `ipLookup.knownCrawlers` to `detectCrawler`;
  only the most relevant list is admitted or not, a less relevant one no longer counts.
- The bypass reason of a request that matches by User-Agent and address changes from
  `crawler-agent-match` to `crawler-ip-match`.
- The new counter `sensepitch_crawler_requests_total`.
- The User-Agents of the crawlers in the release no longer bypass, see "User-Agent entries of
  crawlers in the release are removed"; the tier 2 and 3 ones need a raised `admittedTierLevel`.
- `detectCrawler.crawlerTsv` is replaced by `detectCrawler.crawlerDirectory`, a directory of
  `<operator>/<bot>.yaml` files, see "One YAML file per User-Agent entry".
- `User-Agent` entries have a tier and types and are admitted like lists: the built-in entries of
  tier 2 and 3 get the challenge by default, `excludeTypes` applies to them. A deciding entry is
  reported in the `Sp-Crawler-*` headers and `sensepitch.crawler.*` fields and counted in
  `sensepitch_crawler_requests_total`, which has the new label `match`; new are
  `Sp-Crawler-Match`, `sensepitch.crawler.match` and the bypass reasons
  `crawler-prefix-agent-match` and `crawler-regexp-agent-match`. See "One model for address and
  User-Agent matches".
- A zip added, removed or renamed into the directory reloads the configuration; the new counter
  `sensepitch_known_crawlers_rejected_total` counts rejected reads.

## Limitations

- IPv4-mapped IPv6 addresses are not covered by the fixture. The edge sees IPv4 clients as IPv4
  on a dual stack listener (checked with `DualStackListenerIT`), so they do not occur.
- A crawler address without a `User-Agent` is not admitted, see above.
- `sensepitch_crawler_requests_total` is counted by the deflector: requests to a site without
  protection, or with another protection than the deflector, are not counted.
- The `User-Agent` is only checked by the deflector, for a request without a valid admission
  cookie: a request with one, or to a site without protection, reports only the list of the
  address.
- A regexp entry runs against every `User-Agent` no other way matched, ordinary browsers
  included. Its cost and its backtracking are the responsibility of whoever writes it; the
  length of the `User-Agent` is bounded by the header size limit only.
