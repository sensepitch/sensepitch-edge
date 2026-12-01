# Ideas

New ideas can be added here. An idea should be brief, for which audience its relevant, estimation of importance, a recent and most relevant reference if there is one.

- `ProxyShutdownIT` upstream handler swallows the `IOException` when the proxy has gone before
  the answer; then the exchange never ends and `TestingParameters.stop` waits its whole grace.
  Test speed, low importance, it does not happen in the passing runs. From the `ShadedJarIT`
  stop grace fix, 2026-11-22.
- `ProxyAcceptGraceTest.readinessAndReloadChangeBeforeTheGraceAndConcurrentCallerWaits`: when a
  wait in the `try` runs its full `EVENT_TIMEOUT`, the `finally` calls `first.get`, whose own
  latch wait has timed out too, and that `AssertionError` replaces the original failure. Test
  diagnostics, low importance, it only hides the cause of a failure. From the
  `accept-grace-second-caller-wait` turn, 2026-11-23.
- Other tests that close an `HttpBatchSender` and then stop their JDK test server with
  `TestingParameters.stop` (`OtlpLogDestinationTest.stop`, `HttpBatchSenderTest`,
  `OtlpAllocationIT`, `OtlpSlowStartIT`) can hit the same 10 s stop that
  `OtlpLogDestinationIT.concurrentRequestsUpToTheLimit` had; none was slow in one full gate. A
  shared helper that stops without grace once the sender is closed would cover them. Developers,
  low importance. From the `shorten-otlp-destination-it` turn, 2026-11-27.
- Show deprecation warnings in the normal build (`<showDeprecation>true</showDeprecation>` or
  `-Xlint:deprecation` on `maven-compiler-plugin` in `pom.xml`), so a newly deprecated library
  call shows up when a dependency is upgraded instead of in an occasional manual run. Developers,
  low importance. From the `replace-deprecated-library-calls` turn, 2026-11-27.
- `IpLabelLookup` and `TrieIpLabelLookup` keep a list of string labels per network, which
  only `ReleasedListsKnownCrawlerIpLookup` uses now that the embedded crawler lists are gone; a
  trie typed by the feed would avoid the label strings. Maintainers, low importance, a cleanup without
  operator effect. From the `remove-embedded-crawler-ip-lists` turn, 2026-11-28.
- The deflector detects crawlers by default only when it has a `bypass` block: without one and
  without `detectCrawler`, neither a listed `User-Agent` nor an admitted IP list bypasses, while
  adding an unrelated `bypass.uris` turns detection on with the defaults. A deflector could always
  detect crawlers with the defaults, or only when configured; either is a behaviour change for
  someone. Also, `DefaultBypassCheck` still checks `bypass.remotes` before the crawler and the URIs
  after it, so an excluded crawler on a bypass URI is let through by the URI. Operators, low
  importance. From the `single-crawler-admission-policy` turn, 2026-11-29.
- The number of series of `sensepitch_crawler_requests_total` depends on the types per list of
  the release, which the GitHub pages do not show; the edge could log the number of vendors,
  lists and list-type pairs when it loads the zips, so an operator sees the bound of the counter
  for the release in use. Operators, low importance. From the `count-known-crawler-requests`
  turn, 2026-11-29.
- The minimum body rate no longer counts the time in which the edge holds the client's reads
  (upstream connect, upstream backpressure), but the idle `receiveTimeoutSeconds` and the total
  `receiveBodyTimeoutSeconds` still do: an upstream that does not take the body for the receive
  timeout ends the exchange with a `408` `receive_body_idle` (seen in
  `TimeoutsTest.idleTimeoutRunsOnDuringBackpressure`), counted and logged as if the client was
  slow. Whether a stalled upstream gets a bound of its own, another phase or outcome (e.g. a `504`
  or `upstream_timeout`), or whether the pause should hold the idle timeout too, is the user's
  decision. Operators, low importance, the connection ends either way. From the
  `exclude-read-pauses-from-body-rate` turn, 2026-11-29.
- The gap analysis row for `unservicedHost.defaultLocation` maps `/` to a Gateway API `Exact /`
  rule, but the edge compares the whole request target: `/?utm=x` gets `/NOT_FOUND` from the
  edge, while a path match ignores the query and would redirect it to `/` (inferred from the
  code and the Gateway API path match, not tested). The same `"/".equals(request.uri())` check
  decides the bare-host redirect, see `doc/design/www-redirect-draft.md`. Operators, low
  importance. From the `www-redirect-path-research` turn, 2026-11-29.
- Read a flag from an environment variable with the words of the YAML (`yes`, `no`, `true`,
  `false`, `on`, `off`) and refuse any other: `EnvInjector` uses `Boolean.parseBoolean`, so
  `..._ENABLE=yes` or `=on` is silently `false`, while `enable: yes` in YAML is `true`, and a typo
  passes unnoticed. A behaviour change for a setup that relies on it. Operators, low importance.
  From the `name-record-for-unparsable-config-values` turn, 2026-11-30.
- Let a site opt out of the refusal of a body in `GET`, `HEAD` and `DELETE`, e.g. for an upstream
  API that takes a search query in a `GET` body (Elasticsearch's `_search` is a known example,
  not checked against the production upstreams); today the 400 applies to every site, before
  the site is selected. Operators of such upstreams, low importance until one appears. From the
  `refuse-body-in-get-head-delete` turn, 2026-11-30.
- Add an integration test that reads a large response slowly over a real loopback socket (a
  small receive buffer, a client that reads a few KiB before each `sendTimeoutSeconds` elapses)
  and checks that the send timeout counts partly written buffers: `TimeoutsTest` feeds
  `ChannelOutboundBuffer` by hand, and that the epoll transport reports partial writes through
  `ChannelOutboundBuffer.progress` was not read (NIO was). Developers, medium importance. From the
  `count-sent-bytes-as-send-progress` turn, 2026-11-30.
- Count a `linger` bound of the plain HTTP listener with the `ingress` of that listener: today
  `LingeringClose` takes the label from `ProxyMetrics.ingress(ctx)`, which is `nil_host` on the
  plain pipeline, while the plain listener's `408` uses `ingress="plain_http"`. The two counts of
  one connection have different labels. Operators, low importance. From the
  `close-in-stages-after-early-answer` turn, 2026-11-30.
- `RequestBodyLimitHandler`, `DecoderFailureHandler.rejectBody` and `DownstreamHandler` close an
  exchange whose response already started at once (`ctx.close()`), also while the body is still
  arriving; the client then gets a reset on top of the truncated response. Whether that cut
  should linger too is open, the draft decided only the answers. Operators, low importance. From
  the `close-in-stages-after-early-answer` turn, 2026-11-30.
- Give `sensepitch_tls_hosts_without_certificate` one series per host with the `ingress` label (the
  known hosts are configured, so the cardinality stays bounded, as for
  `sensepitch_edge_server_live`), so an alert names the host without reading the log; and list
  such hosts as `missing` in the `Certificates loaded:` startup line and the reload changes.
  Operators, low importance, the warning names them today. From the
  `accept-known-host-without-certificate` turn, 2026-11-30.
- Preserve request framing in `DownstreamHandler.stripHopByHopHeaders`. Removing framing headers
  while forwarding the body can desynchronize a pooled upstream connection. Reject invalid
  framing before forwarding, or preserve valid framing when stripping hop-by-hop headers. This
  was inferred from the code. Security, upstream operators, high importance. From the
  `switch-upstream-header-groups` turn, 2026-11-30.
- `RecordConstructor`: a record component of a parameterized type other than `List` or `Map`
  (e.g. `Set<String>`) falls through to `construct((Class) type, ...)` and would fail with a
  `ClassCastException` instead of a message that names the unsupported type, and the refusal
  message in `construct` calls `targetType.getName()` after checking `targetType != null`
  (inferred from the code, not tested; no config record has such a component today). Rejecting
  an unsupported component type with its name, or dropping the null check, would close the two
  uncovered branches of `construct` and `createValueObject`. Developers, low importance. From the
  `cover-risky-missed-branches` turn, 2026-11-30.
- Validate `tokenGenerators[].prefix` when the configuration is loaded: exactly one character,
  unique within the list. Today only the first character is used, a missing prefix of a `legacy`
  generator fails with a `NullPointerException` and two entries with the same first character
  silently replace each other. Operators, low importance, a breaking change only for odd
  prefixes. From the `accept-versioned-admission-tokens` turn, 2026-11-30.
