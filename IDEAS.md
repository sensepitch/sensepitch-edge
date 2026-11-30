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
- Close the replaced MaxMind `Reader`s (`IpInfoCountryAndAsnLookup`, GeoIP2) when a reload
  replaces the IP lookup; today the memory mapping and the disk space of a replaced 24 MB
  database stay until the buffer is garbage collected. Operators, low importance, daily updates
  pile up only between collections. From the `ip-database-volume-research` turn, 2026-11-23.
- A `ConfigReloadTest` case for a truncated IP database: maxmind-db 3.2.0 throws
  `IllegalArgumentException`, not `InvalidDatabaseException`, for a cut file, and only the
  `RuntimeException` catch in `Proxy.reload` keeps the active configuration. Developers, medium
  importance, guards the half-written download case. From the `ip-database-volume-research`
  turn, 2026-11-23.
- Answer a decoder failure in the request body too, e.g. a malformed chunk size: Netty passes it
  on as a `LastHttpContent` with a failed `decoderResult()` (inferred, not traced), which
  `DecoderFailureHandler` lets through, so the upstream may see a truncated body as complete.
  Operators, medium importance, a client error would end as an upstream answer. From the
  `answer-http-decoder-failures` turn, 2026-11-24.
- Give `Deflector.deriveServerIpv4Address()` a seam for `PublicIpv4Finder.findFirstPublicIpv4()`
  so its present-address, absent-address, and `SocketException` fallback paths are unit-tested
  deterministically instead of varying by whether the test host has a public IPv4. Developers, low
  importance, removes host-NIC coverage variance. From the
  `test-public-ipv4-finder-deterministically` turn, 2026-11-26.
- Add the default `Strict-Transport-Security` also to responses the edge generates itself
  (protection challenge, `FallbackHandler` pages, `ExceptionHandler` error pages, unserviced host
  answers); today only forwarded and configured static responses (these responses simulate an upstream) carry it, since only those pass
  `DownstreamHandler.write` with an upstream attached. Operators, medium importance, a client
  whose first response is a challenge learns no policy.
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
- The plain HTTP redirect takes its port from `listen.httpsPort`
  (`HttpToHttpsRedirectHandler#redirectAuthority`); with Kubernetes item 9's `hostPort` 443 to
  container port 17443 the `Location` would be `https://<host>:17443/...`, unreachable from
  outside. A separate public HTTPS port for the redirect, or the chart setting it, would fix it.
  Operators, high importance once item 9 ships. From the `acme-http01-solver-route-research`
  turn, 2026-11-28.
- Watch the nearest existing ancestor of a referenced file whose directory is missing
  (`ConfigFileWatcher#takeReferencedFiles`), so a known crawler directory or certificate
  directory created after a rejected reload retries it without `POST /reload`. Operators, low
  importance, the directory usually exists before the edge starts. From the
  `reload-known-crawler-zips` turn, 2026-11-28.
- `IpLabelLookup` and `TrieIpLabelLookup` keep a list of string labels per network, which
  only `KnownCrawlerLists` uses now that the embedded crawler lists are gone; a trie typed by
  the feed would avoid the label strings. Maintainers, low importance, a cleanup without
  operator effect. From the `remove-embedded-crawler-ip-lists` turn, 2026-11-28.
- A value refused by a config record's compact constructor (e.g. `listen.connection.maxHeaderSize:
  0`) reaches `Main.parseConfig` callers as an exception whose message is only
  `java.lang.reflect.InvocationTargetException`; the reason is in the root cause
  (`RecordConstructor` calls `build()` by reflection). Unwrapping it there would put the record's
  message and the YAML line first. Operators, low importance, the stack trace still has it
  (inferred, not checked in the startup log). From the `configurable-http-decoder-limits` turn,
  2026-11-28.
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
- Fixed the bullet "Watch the nearest existing ancestor of a referenced file whose directory is
  missing" above: `ConfigFileWatcher` watches that ancestor and registers one level deeper on each
  check until the directory itself is watched, so a directory created after a rejected reload
  retries it without `POST /reload` (on ea1b05a, `ConfigReloadTest`'s IP database renamed in with
  its directory got no reload within 10 s). A directory that exists but cannot be watched, e.g.
  without read permission, is still only logged. From the `watch-ancestor-of-missing-directory`
  turn, 2026-11-29.
- A reload rejected for a truncated IP database says only "Configuration rejected: newLimit >
  capacity: (125 > 116)", without the file: maxmind-db throws an `IllegalArgumentException`
  without the name, unlike its `InvalidDatabaseException` for a file that is no database.
  Wrapping the open in `IpInfoCountryAndAsnLookup` with the path would tell the operator which
  file the downloader left broken. From the `ip-database-rename-watcher-test` turn, 2026-11-29.
- Fixed the bullet "A reload rejected for a truncated IP database says only ..." above: every
  IP database the edge opens (IPinfo and both GeoIP2 files) is now refused as `Cannot read IP
  database <path>: <reason>`, in `CombinedIpTraitsLookup` rather than in
  `IpInfoCountryAndAsnLookup`, so the GeoIP2 readers are covered too. The message reaches startup,
  the watcher's rejected reload and `POST /reload` with a `java.io.IOException: ` prefix from
  the `RuntimeException` wrap in `EdgeState`, like a missing file's `NoSuchFileException`. From
  the `name-file-in-ip-database-errors` turn, 2026-11-29.
- Fixed the bullet "A value refused by a config record's compact constructor" above: the
  refusal now reaches startup, the watcher's rejected reload and `POST /reload` as
  `Invalid <Record> in line <n>: <reason>` (`from <PREFIX>*` for environment variables), see
  `RecordConstructor#build`. Left open: an unparsable number, e.g. `maxHeaderSize: abc`, still
  fails with the `NumberFormatException` of `Integer.valueOf`, without record or line, and its
  message contains the value (read in the code, not tested). Operators, low importance. From the
  `unwrap-config-validation-errors` turn, 2026-11-29.
- Found and fixed: the shutdown drain did not reach the plain HTTP listener. Its connections are
  tracked by `TrackIngressConnectionsHandler`, but only `IngressTimeoutHandler` of the TLS
  pipeline acted on `ShutdownEvent.SHUTDOWN`, so a port-80 connection without a complete head
  (e.g. a browser preconnect) held the drain until its deadline, by default about 3.3 s (seen in
  `PlainHttpReceiveTimeoutTest` on 1218603: the channel stayed open).
  `PlainHttpReceiveTimeoutHandler` now closes it at once, without a 408. Operators, medium
  importance, every graceful shutdown with such a connection waited. From the
  `drain-idle-plain-http-connections` turn, 2026-11-29.
- Done: the bullet "The plain HTTP redirect takes its port from `listen.httpsPort`" is fixed by
  the optional `listen.redirectHttpsPort` (default `0`, uses `httpsPort`); the chart sets it to
  443. From the `public-https-port-for-redirect` turn, 2026-11-29.
- Done: the default `Strict-Transport-Security` is now also on the responses the edge generates
  itself (the bullet above), by `StrictTransportSecurityHandler` at the front of
  `Proxy#addHttpHandlers`. Not covered by a test of its own: a `408` of `IngressTimeoutHandler`
  passes the same handler (inferred from the pipeline order). From the
  `hsts-on-edge-generated-responses` turn, 2026-11-29.
- Tested the gap of the bullet above: through the production pipeline,
  `HstsOnTimeoutResponsesTest` sees exactly one default policy on the `408` of the receive timeout,
  both for a connection that sends no byte and for a partial head, and `CompleteTest` on the `502`
  of an upstream connect failure and a static `500`. A stalled body to a static site gets no `408`:
  the site answers at once with a `200` that carries the policy, and the receive timeout closes
  silently (`receive_after_send`). The `408` of a stalled body to an upstream still passes the
  handler only by inference, since the production pipeline cannot be given a stub upstream. From
  the `test-hsts-on-timeout-responses` turn, 2026-11-29.
- Confirmed and fixed the bullet "Answer a decoder failure in the request body too" above: Netty
  4.2.21 passes a malformed chunk size, a missing chunk CRLF and an invalid trailer on as an empty
  `LastHttpContent` with a failed `decoderResult()`, and the upstream got the end of the
  truncated body (seen in `DecoderFailureHandlerTest`); `DecoderFailureHandler` now drops it and
  answers `400` or closes. Left open: like the 413 of `RequestBodyLimitHandler`, the `400` is
  written while the upstream is still attached, so an upstream response arriving between the
  write and the close could follow it on the wire (inferred, not reproduced). Operators, low
  importance. From the `reject-malformed-chunked-body` turn, 2026-11-29.
- Reproduced and fixed the open race of the bullet above for the `400`: with the write of the
  `400` still pending, an upstream response was forwarded after it (seen in
  `DecoderFailureHandlerTest.upstreamResponseDuringThe400WriteIsNotForwarded`, `400` followed by
  the upstream's `200` on the wire). `DecoderFailureHandler` now ends the exchange through
  `DownstreamHandler#completeWithError`, which drops the upstream before the `400` is written.
  The `413` of `RequestBodyLimitHandler` (branches `claude/optional-max-request-body-bytes` and
  `claude/terminal-request-body-refusal`) is still written from its own context in front of
  `DownstreamHandler` and very likely has the same window (inferred, not reproduced there).
  Operators, medium importance. From the `drop-upstream-before-body-400` turn, 2026-11-29.
- A 413 for a chunked body over `maxRequestBodyBytes`, like the 408 of `receiveBodyTimeoutSeconds`,
  is written while the upstream of the exchange is still attached; it is dropped only on the close
  after the flush. An upstream response that arrives between the write and the close could follow
  the error response on the wire (inferred from the code, not reproduced). Dropping the upstream
  first, as `DownstreamHandler.completeWithError` does, e.g. by an event the `DownstreamHandler`
  handles, would close the window. Operators, low importance, the client's own connection is
  closed right after. From the `optional-max-request-body-bytes` turn, 2026-11-29.
- A request head pipelined behind an unfinished exchange passes `RequestLoggingHandler` before a
  later handler drops it (`RequestBodyLimitHandler` after a refusal, `DownstreamHandler` with
  "another request is unexpected", inferred). Its `channelRead` replaces `request` and sets `response` to
  `null`, so when the pending 413 or 400 completes, the request log line is lost and
  `sensepitch_request_log_errors` counts one error instead (seen in
  `RequestBodyLimitTest.pipelinedRequestWhileThe413IsWrittenIsDropped`: no line, the error
  counter at 1; the exception itself not inspected). Ignoring a head while a response is pending
  would keep the log of the exchange. Operators, low importance. From the
  `terminal-request-body-refusal` turn, 2026-11-29.
- Reproduced and fixed the open race of the `413` bullet above (`optional-max-request-body-bytes`
  turn): with the write of the `413` for a chunked body over `maxRequestBodyBytes` still pending,
  the upstream's `200` was forwarded after it (seen in
  `RequestBodyLimitTest.upstreamResponseDuringThe413WriteIsNotForwarded` on 06cf9e3, `413`
  followed by `200` in the held writes). `RequestBodyLimitHandler` now ends the exchange through
  `DownstreamHandler#completeWithError`, as `claude-private/drop-upstream-before-body-400` does
  for the `400`. The `408` of `receiveBodyTimeoutSeconds` is still written from
  `IngressTimeoutHandler`'s own context in front of `DownstreamHandler` and very likely has the
  same window (inferred, not reproduced). Operators, medium importance. From the
  `drop-upstream-before-body-413` turn, 2026-11-29.
- Reproduced and fixed the `408` window that the `drop-upstream-before-body-413` turn inferred:
  with the `408` of a stalled body (`receive_body_idle` or `receive_body_total`) still being
  written, the upstream's `200` was forwarded after it (seen in
  `TimeoutsTest.upstreamResponseDuringThe408WriteIsNotForwarded` on ea1b05a, `408` followed by
  `200`). `IngressTimeoutHandler#answerRequestTimeout` now ends the exchange through
  `DownstreamHandler#completeWithError`, as the `400` and `413` branches do; the `receive_body_rate`
  `408` of `claude-private/minimum-receive-body-rate` goes through the same method. The same test
  run showed that a `408` the client did not read was never closed; it now passes the send
  timeout. Operators, medium importance. From the `drop-upstream-before-body-408` turn,
  2026-11-29.
- The minimum body rate no longer counts the time in which the edge holds the client's reads
  (upstream connect, upstream backpressure), but the idle `receiveTimeoutSeconds` and the total
  `receiveBodyTimeoutSeconds` still do: an upstream that does not take the body for the receive
  timeout ends the exchange with a `408` `receive_body_idle` (seen in
  `TimeoutsTest.idleTimeoutRunsOnDuringBackpressure`), counted and logged as if the client was
  slow. Whether a stalled upstream gets a bound of its own, another phase or outcome (e.g. a `504`
  or `upstream_timeout`), or whether the pause should hold the idle timeout too, is the user's
  decision. Operators, low importance, the connection ends either way. From the
  `exclude-read-pauses-from-body-rate` turn, 2026-11-29.
- Fixed on this branch the note of the `resume-reads-after-failed-connect` bullet (branch
  `claude-private/resume-reads-after-failed-connect`, 66fb697): the connect pause of the minimum
  body rate ended only when the upstream connect succeeded, so after a failed connect the rate
  deadline was never due and a body trickled to a dead upstream was bounded by the idle timeout
  only (seen in `TimeoutsTest.failedUpstreamConnectEndsTheRatePause` on d82c9e7: still open at
  26 s). `DownstreamHandler` now ends the pause before the success and failure branches. When
  this meets 66fb697, which turns the reads on again in the failure branch, the merged connect
  listener must keep the pause end for both outcomes. Operators, low importance until the
  branches meet. From the `end-rate-pause-on-failed-connect` turn, 2026-11-29.
- A pipelined request head no longer replaces the exchange in `RequestLoggingHandler`, but it
  still passes the handlers before the one that refuses it. `SiteSelectorHandler.setRoute` and
  `DeflectorHandler.setProtectionOutcome` then report for it into the log of the first request:
  the route (the last report wins) can be the pipelined one (inferred from the code, not tested).
  Refusing a head while an exchange is in progress right after `RequestLoggingHandler` would keep
  the log exact. Operators, low importance. From the `keep-pipelined-request-log` turn,
  2026-11-29.
- Reproduced and fixed the bullet "A pipelined request head no longer replaces the exchange"
  above (`keep-pipelined-request-log` turn), which was worse than a wrong route in the log: the
  head passed `SiteSelectorHandler`, which replaced the `DownstreamHandler` of the waiting
  exchange, so its "another request is unexpected" check never ran in the production pipeline.
  Seen in `PipelinedRequestTest` on e05bc66, with `/1` waiting for its upstream: a pipelined
  `/2` went to a second upstream connection; for a protected site the challenge `403` was written
  before the `200` of `/1`; a known host without a site got a `307` and an unknown host a `400`
  with a close; while `/1` was responding, `/2` was forwarded and the connection stayed open.
  `RequestLoggingHandler` now refuses the head itself through
  `DownstreamHandler#refuseAnotherRequest`. Operators, high importance, a client could get the
  answer of another request. From the `refuse-pipelined-head-before-routing` turn, 2026-11-29.
- Found and fixed on `claude-private/refuse-pipelined-head-before-routing` (c6a4861): a request
  head read while the last write of the previous response was still pending (a slow reader)
  started the next exchange in `RequestLoggingHandler` and `DownstreamHandler`, but the write
  listener of `IngressTimeoutHandler` then overwrote its state. Seen in `TimeoutsTest` on c6a4861:
  a waiting `GET` got a `408` `receive_head` at the receive timeout instead of its response or
  the `504`, and a shutdown closed it at once; a `POST` whose head came first was closed after
  its body although answered with keep-alive; a stalled body got the `502` of `send_body_idle`
  after the send timeout, or a close counted as `receive_after_send`; and after a response to a
  `Connection: close` request the next request was forwarded and the connection stayed open.
  Left open: the request dropped in that last case is logged as `499` (`client_aborted`), since
  `RequestLoggingHandler` started it before `IngressTimeoutHandler` dropped it. Operators, low
  importance. From the `keep-timer-state-of-next-exchange` turn, 2026-11-29.
- Fixed the leftover of the `keep-timer-state-of-next-exchange` bullet (4a8712b): a request read
  while the last write of a response that closes the connection was pending was logged as a
  second line with `499` (`client_aborted`) and counted as started, although it was never
  processed. Seen in `TimeoutsTest.requestAfterClosingResponseIsNotLogged` on 4a8712b for a
  `Connection: close` request, HTTP/1.0, a response without length and a shutdown before or
  during the response; when the pending write failed, the first request was even logged as
  `200`. `RequestLoggingHandler` now drops such a request and logs the first one with the result
  of its write. From the `skip-log-of-request-after-close` turn, 2026-11-29.
- The gap analysis row for `unservicedHost.defaultLocation` maps `/` to a Gateway API `Exact /`
  rule, but the edge compares the whole request target: `/?utm=x` gets `/NOT_FOUND` from the
  edge, while a path match ignores the query and would redirect it to `/` (inferred from the
  code and the Gateway API path match, not tested). The same `"/".equals(request.uri())` check
  decides the bare-host redirect, see `doc/design/www-redirect-draft.md`. Operators, low
  importance. From the `www-redirect-path-research` turn, 2026-11-29.
