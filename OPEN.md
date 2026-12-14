# Open

Open questions and work outside this project or not yet clear enough to do, e.g. research,
documentation that could not be read, or changes to another repository. An entry moves to
[TODO.md](TODO.md) when it becomes clear work in this project.

## Kubernetes, direct node ingress

The items are those of "Kubernetes, direct node ingress" in [TODO.md](TODO.md).

- [ ] Item 9: check whether the clients that matter (e.g. payment provider webhooks) retry on a
  refused connection, which a node restart with `maxSurge: 0` causes.
- [ ] Item 12: confirm that cert-manager supports the production DNS provider (built in or
  webhook), set up the challenge zone and the `_acme-challenge` CNAMEs, and try
  `cnameStrategy: Follow`; then check the DNS-01 exchange once against Let's Encrypt staging.
- [ ] Item 14: find how the external-dns version used treats a cordoned node.
  - [ ] 16. find what the chart or the edge lacks for the two production configurations (shop
  production, staging and demo, see "Production configurations versus Gateway API" in
  [3-gap-analysis.md](doc/kubernetes-support/3-gap-analysis.md)): `localhost:<port>` upstreams
  become Service names, the upstream still served by old infrastructure (`127.0.0.1:3080`) a host
  address on the private network. Record what does not fit in the gap analysis and add an entry
  here per gap; the ported values live in the deployment repository, see [OPEN.md](OPEN.md).
  - BLOCKED: the ported production values are in the deployment repository, not available here.
  - P1: shows early what the chart or the edge lacks.

## Crawler entries

- [ ] Recognize bots that only a Web Bot Auth signature identifies, without a `User-Agent` to
  match: ChatGPT agent (`https://chatgpt.com`), Shopify Cloudsurf emulating a phone, the quick
  actions and CDP sessions of Cloudflare Browser Run. An entry needs a `User-Agent` today; decide
  how an entry without one is modelled. See "Crawlers without published IP" in
  [crawler-detection.md](doc/design/crawler-detection.md).

- [ ] Complete the crawler entries whose documentation could not be read on 2026-12-09: the
  reverse DNS suffixes of `huawei/petalbot`, the `User-Agent` of Instapaper (no entry yet), and
  whether Moz documents more for `moz/dotbot`; check the Baiduspider fragment against a logged
  `User-Agent`. See "Crawlers without published IP" in
  [crawler-detection.md](doc/design/crawler-detection.md).
- [ ] Propose Seznam, Sansec, idealo, MetaJob and Channable for the Sensepitch Known Crawlers
  release: they publish IP lists (idealo for two of its four bots, Channable for its imports
  only, not its image downloader); remove their `User-Agent` entries once a release has them.
  See "Review of the older entries" in [crawler-detection.md](doc/design/crawler-detection.md).
- [ ] Find the documentation of BLEXBot, Owler, trendictionbot, Adbeat, YaK, Twitterbot and
  WhatsApp, which could not be read on 2026-12-09, and confirm their `User-Agent`s; drop an entry
  whose bot no longer exists. See "Review of the older entries" in
  [crawler-detection.md](doc/design/crawler-detection.md).

## WAF

- Instead of having explicit regexps to allow image access, we could allow any `*.jpg`, 
  but detect links that try to address a php in the path, like /xy/index.php/hello.jpg
