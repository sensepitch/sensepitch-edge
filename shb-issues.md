# shb feature requests

## Issue 1

**Title:** Open-loop mode: send requests at a fixed rate and measure latency from the scheduled send time

**Body:**

**Background:** [Sensepitch Edge](https://github.com/sensepitch/sensepitch-edge) is a
low-latency reverse proxy for public-facing sites, built on Java 25 and Netty. Its
[benchmark](https://github.com/sensepitch/sensepitch-edge/tree/main/performance-test/benchmark)
compares the edge with NGINX and HAProxy as TLS reverse proxies, over HTTP/1.1 and HTTP/3.
shb drives every step. We chose it because it speaks HTTP/3 and was not the bottleneck,
unlike vegeta, which limited our runs on one machine.

**Why this matters to us:** low tail latency is the project's main goal, and stalls such
as GC pauses are the risk a JVM-based proxy has to prove it controls against NGINX and
HAProxy. Today our README has to warn that the published tail latencies come from a closed
loop and look better than real clients would see them. An open-loop mode would let us
publish honest p99/p99.9 figures at a fixed load, for HTTP/1.1 and HTTP/3, with one tool.

**The problem:** shb is closed loop only: each connection sends its next request only after the answer to
the previous one arrives. So the load follows the speed of the server, and requests per
second are the result.

I'd also like to measure the other way round: a fixed load, with latency as the result.
For example, the p99 of several proxies at 20,000 req/s, a load that all of them handle.
This is how thousands of independent clients behave.

The difference shows in the tail. When a server stalls (e.g. a GC pause), a closed loop
stops sending. The requests that would have waited during the stall never happen, so they
are missing from the latencies ("coordinated omission"), and the tail looks better than
real clients would see it.

Proposal:

- `--rate <req/s>` (or `-R`, as in wrk2): requests are scheduled at a fixed arrival rate,
  spread over the connections/streams.
- Latency is counted from each request's *scheduled* send time, not from the time it was
  actually sent. A stall then delays every request that should have gone out during it.
- When all connections/streams are busy, the next request is queued rather than dropped,
  so the queueing delay is in the latency. The report counts how many requests were late
  or missed their slot.
- Works for HTTP/1.1, HTTP/2 and HTTP/3. I want to stay with shb for all modes, because
  running a second load generator for one mode only would not last. vegeta and wrk2 don't
  speak QUIC at all.

Prior art: wrk2 `-R` (corrects for coordinated omission), vegeta `-rate`, k6
`constant-arrival-rate`, h2load `--rps` (nghttp2; requests per second per client, also
over HTTP/3 when built with ngtcp2. As far as I know it throttles sending but measures
latency from the actual send, so it doesn't correct for coordinated omission).

---

## Issue 2

**Title:** Add a `--version` option

**Body:**

`shb --version` fails with "unexpected argument '--version' found".

**Why this matters to us:** the
[Sensepitch Edge benchmark](https://github.com/sensepitch/sensepitch-edge/tree/main/performance-test/benchmark)
uses shb for every measurement and commits a summary of each run. A summary records the
machine and the version of every tool (JDK, NGINX, HAProxy, shb), so results can be compared
over months and a change in the numbers can be traced to a change in the setup. For shb it
can only record a sha256 of the binary, which can't be traced back to a release or commit.
So when shb improves (e.g. the batching options), we can't tell from the results which runs
are comparable.

Proposal: `-V, --version` prints the crate version, and ideally the git commit
(e.g. `shb 0.x.y (abc1234)`). With clap this is `#[command(version)]`. It would also help
to put the version in the `-j` JSON report, so each result file says which shb made it.

Prior art: `h2load --version`, `wrk -v`, `vegeta -version`.
