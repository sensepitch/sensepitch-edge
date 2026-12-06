# Test speed

Design notes for how the build runs the tests and why it is set up this way: what was measured,
what was changed, and what was tried and dropped. The rules for writing tests are in
[`AGENTS.md`](../../AGENTS.md); this document records the reasoning behind them. Open work is in
[`TODO.md`](../../TODO.md#fast-tests-without-flakiness) (section "Fast tests without flakiness")
and [`NOT-YET.md`](../../NOT-YET.md) (section "Build, tests").

All numbers were measured on 2026-11-14 on one developer machine (16 cores, Java 25) with
`./mvnw clean ...`. Runs vary by about ±1 s, so differences below 2 s are noise unless they were
confirmed by alternating runs in one session. Where that was done, it is said.

## Purpose and scope

`./mvnw test` is run after every change, `./mvnw verify` before every commit. Both should be as
fast as they can be without checking less.

Two rules bound everything below:

- **`./mvnw test` is the full smoke test.** The unit tests alone cover everything that is unit
  testable. `./mvnw verify`, with the integration tests and the JaCoCo floor, is the final check,
  not the only place where code of ours runs. A test is not moved to `*IT` to make the unit tests
  faster when that takes coverage away from them.
- **Nothing is made faster by making it check less.** Every change here was verified by breaking
  an assertion on purpose and seeing the build fail. Two attempts that looked fine failed exactly
  this check, see [Serenity](#serenity-reporting-is-off-step-objects-are-plain).

## Overview

| | Start of the work | Now |
|---|---|---|
| `./mvnw clean verify` | about 50 s | about 33 s |
| unit test phase (surefire, with JaCoCo) | about 21 s | about 9.5 s |
| integration test phase (failsafe) | about 16.5 s | about 11 s |

Where the unit test time went at the start, and what became of it:

| Cost | Size | Now |
|---|---|---|
| Serenity recording and reporting | about 5 to 7 s | off by default |
| Test classes one after the other | about 11 s of tests | concurrent, except 8 isolated classes |
| Tests waiting on real timers | about 6 s | unchanged, see [Planned improvements](#planned-improvements) |
| JaCoCo agent | about 2 s | kept, skippable with `-Dfast` |
| JVM start and warm-up | 1.5 to 2.5 s | fixed |
| C2 compilation in the test JVM (measured 2026-11-28, 16 cores) | about 1.6 s wall, half the CPU | C1 only |

The switches, all in the [`pom.xml`](../../pom.xml):

| Switch | Effect |
|---|---|
| `-Dtest.parallel=false` | test classes one after the other, as before |
| `-Dserenity.reports` | Serenity records the tests in `target/serenity-reports` |
| `-Dfast` | no JaCoCo, no delombok and Javadoc, no format check; all tests still run |
| `-Djacoco.skip`, `-Dmaven.javadoc.skip -Dlombok.delombok.skip`, `-Dspotless.check.skip` | the parts of `-Dfast` one by one |

## Design decisions

### Run the OCI smoke test with the excessive tests

`OciImageIT` runs the image through Docker and is tagged `excessive` (see "Excessive tests run
nightly"): the standard Maven gate needs neither Docker nor container image downloads, the nightly
build runs it. The `excessive` profile builds the image from the shaded JAR of the same build in
`pre-integration-test`, so it always tests the code of that build; before 2026-12-01 a separate
`oci-image` profile tested an image built beforehand by hand, and the test showed as skipped in
every other run. It is not a JVM measurement like the other excessive tests, but shares their
reason to stay out of the gate: it needs Docker and adds no coverage.

### Test classes run concurrently in one JVM

Surefire runs the unit tests with JUnit's parallel execution: classes concurrently, the methods
of a class in order, as many threads as CPU cores (`junit.jupiter.execution.parallel.*`, set on
surefire only). Measured with alternating runs: the unit test phase went from about 20.5 s to
about 15 s, before the Serenity change.

- Methods stay sequential, because test classes keep servers, ports and fields per class, and
  [`LogCapture`](../../src/test/java/org/sensepitch/edge/LogCapture.java) resets per thread before
  each test.
- The number of threads follows the cores, so one CPU means a sequential run and the test runner
  never oversubscribes the machine.
- It is set for surefire only. Integration tests and runs from an IDE stay sequential.

### The unit test JVM compiles with C1 only

Surefire starts the unit test JVM with `-XX:TieredStopAtLevel=1` (property `test.jitArgLine` in
the [`pom.xml`](../../pom.xml)), as `.mvn/jvm.config` does for Maven's own JVM. The unit tests
are short and run on many threads at once, so most of the CPU of the run went into C2
compilation of code that ran only a few times: run sequentially, all test classes together took
6.4 s, run concurrently the same classes took 37 s, and the CPU, not waiting, set the wall time.
Measured on 2026-11-28 on a 16 core machine, `./mvnw -q test` after a build, three alternating
runs each: with C2 6.9 to 7.3 s wall and 46 to 50 s user CPU, with C1 only 5.3 to 5.8 s and 21 to
23 s. All tests passed, coverage was unchanged (the known variance of two branches).

The integration tests keep the production JIT: they run against the real thing, and the
`excessive` tests, which measure allocation and timing, are integration tests. A unit test that
depends on C2 optimizations, e.g. allocations removed by escape analysis, belongs there too;
`CircuitBreakerBDDTest.closed_doesNotAllocate` passes with C1, its code allocates nothing in the
first place. `-Dtest.jitArgLine=` runs the unit tests with C2.

### Classes that depend on JVM wide state run alone

A test class that reads state shared by the whole JVM carries `@Isolated` with a `// alone:`
comment giving the reason. JUnit then runs it while no other class runs. Today these are:

| Class | Reason |
|---|---|
| `ConfigFileWatcherTest`, `AsyncRequestLogWriterTest`, `OtlpLogDestinationIT`, `ProxyShutdownIT`, `ExternalTcpIT` | capture the log of all threads |
| `LoggingTest`, `Log4jOutputTest` | capture what arrives in Log4j2, change a Log4j2 level |
| `MetricsAndMemoryTest` | asserts on memory counters of the JVM |

The first two groups are enforced: `LogCapture.ofAllThreads()` and
[`Log4jCapture`](../../src/test/java/org/sensepitch/edge/Log4jCapture.java) throw when the test
class is not `@Isolated`. A new test cannot bring the cross talk back by accident.

Isolation is the expensive answer, an isolated class contributes its full duration to the wall
clock. `OtlpLogDestinationTest` alone was 3.6 s; on simulated time it captures per thread, is no
longer isolated and takes 1.3 s (2026-11-23). The better answer is to remove the shared state,
see [Planned improvements](#planned-improvements).

### The log is captured per thread, not from Log4j2

Parallel execution was only possible after the log capture stopped being global. Before, a
capture attached an appender to the Log4j2 root logger, so every capturing test saw the log lines
of all tests running at the same time, and 25 test classes captured, including all slow ones.

Now the loggers of the proxy do not write to Log4j2 in tests.
[`DiagnosticLogSink.Factory`](../../src/main/java/org/sensepitch/edge/DiagnosticLogSink.java) is replaced before
the first test class loads, by a JUnit `LauncherSessionListener`, with the
[`TestingLogSink`](../../src/test/java/org/sensepitch/edge/TestingLogSink.java). It stores the records per
logging thread; a test reads what its own thread logged.

- A logger asks the factory once, when it is created, so production code pays nothing when
  logging. A record in a test is one thread local lookup and a list add, nothing is formatted
  until a test reads it.
- The same design is used by slf4j-test, which keeps events in thread locals with getters for the
  current thread and for all threads. The `ListAppender` of Log4j2 is shared by the JVM and its
  maintainers state that it does not support concurrent tests.
- Code that logs from its own threads, e.g. a sender or an event loop, cannot be read per thread.
  For it there is `LogCapture.ofAllThreads()`, at the price of `@Isolated`.
- A test waits for a record of another thread with `LogCapture.await` instead of polling: each
  record notifies the waiters on one monitor of the sink, and only while a waiter exists, so
  logging takes no shared lock otherwise. `RequestLogCapture.awaitLine` does the same for the
  request log. Both were added on 2026-11-27; a test of each would run into its 10 s bound
  without the notification (`LogCaptureTest`, `RequestLogCaptureTest`).
- Two details the first versions got wrong, both found by flaky tests: a thread that ended keeps
  its buffer until the next reset, otherwise what short lived threads logged disappears; and a
  pool thread that erases its thread locals between tasks gets its buffer back, not a new one.
- Trace is enabled in tests so the trace code is covered, but trace records are dropped. Trace
  output is a debugging aid and no acceptance criterion, no test asserts on it.

### Config watcher tests wait on their own fixture

[`ConfigFileWatcherTest`](../../src/test/java/org/sensepitch/edge/ConfigFileWatcherTest.java) uses
a semaphore signalled after each watcher check. The test waits and rechecks its reload assertion
without running the watcher itself. A permit keeps a notification that arrived before the wait.

A test that must act before the worker sees an event holds the worker in the same override
(`holdWorker`, `releaseWorker`). `deletedAndRecreatedDirectoryIsWatchedAgain` needs this: the
reload has to find the key of the deleted directory still registered. Without the hold the worker
dropped that key first in 5 of 6 runs, and the replacement branch of `ConfigFileWatcher` was
covered only sometimes, which kept the JaCoCo floor down. With it: covered in 8 of 8 runs
(2026-11-27).

The worker dropping the invalid key of a deleted directory (`!key.reset()` in `watch`) still
depended on the JDK: in that test the old key is queued only if the watch service signals it
before the forced reload cancels it. With all 16 cores busy, 3 of 12 runs of the watcher tests
missed those lines, which dropped the line ratio of a full gate under the floor once.
`deletedDirectoryLosesItsRegistration` now deletes a watched directory without a reload, so only
the worker can drop the registration, and waits for that; 12 of 12 loaded runs covered it
(2026-11-29).

The check of the next level after registering the ancestor of a missing directory
(`watchDirectoryOrAncestor`) guards a directory created between the walk and the registration, a
race of microseconds. No test aimed at it; the full gate reached it by chance. In the flaky test
hunt of 2026-12-05 (run 47567210831, hosted runner, 5 runs at a time) 8 of 25 runs missed its one
branch, which dropped the branch ratio under the floor; the watcher and reload tests alone never
covered it in 11 local runs with all cores busy. The package-private `isDirectory` seam now lets
`directoryCreatedWhileItsAncestorIsRegisteredIsWatched` create the directory at that moment.

### Serenity: reporting is off, step objects are plain

Serenity is used for the step chains of the `*BDDTest` classes. Its reporting is not used by the
build and was the largest single cost: `SerenityTestExecutionListener` records every test once
the first Serenity class ran, writes 1163 files to `target/serenity-reports` and generates
reports at the end of the run. Measured with alternating runs: unit test phase 13.3 s and 14.6 s
with the listener, 9.6 s and 9.5 s without.

The listener is deactivated by default (`test.deactivatedListeners`). That is only safe because
of how the step objects are created:

- A step object injected with `@Steps` is a Serenity proxy. A failing assertion in a step is
  recorded and the step returns normally. `SerenityJUnit5Extension.afterEach` throws the failure
  later, if the listener started a test outcome whose name matches the test method.
- Without the listener there is no such outcome: the failing step passes. This is why the first
  attempt to deactivate the listener was reverted.
- With the listener, the name does not match for a `@ParameterizedTest`: the failing step passes
  as well. This was an existing hole, in the two parameterized tests of
  `AdmissionChecksumBDDTest`, found only because broken assertions were tried in both modes.
- A step object created with `new` is a plain object. `@Step` is a marker for the reader and an
  assertion throws at once, whatever Serenity does.

So step objects are created with `new` everywhere, and
[`SerenityUsageTest`](../../src/test/java/org/sensepitch/edge/SerenityUsageTest.java) fails when
a test class injects one.

### Waste in single tests is removed, margins are not cut

Two tests were slow for no reason and were fixed:

- `ProxyShutdownIT`, 7.7 s to 3.2 s: the test upstream slept for 5 s, and stopping it at the end
  of the test waited for the rest of the sleep. The sleep now ends with the test.
- `AdmissionChecksumBDDTest`, 1.7 s to 0.3 s: one test called steps 768 times in a loop, at the
  time on a Serenity proxy that analyses the stack on every call. It is one step now.

What was not done: shortening sleeps, backoffs and flush intervals of tests that wait on real
timers. Each of them trades a few hundred milliseconds for a tighter margin under load, and
parallel execution adds load. The answer for these tests is a clock they control, see
[Planned improvements](#planned-improvements).

### Asynchronous waits share one upper bound

[`TestingParameters`](../../src/test/java/org/sensepitch/edge/TestingParameters.java) bounds
completion waits at 10 seconds and reports which condition failed. Test HTTP servers use the same
grace period at teardown: a server queues a received post before writing its answer, so closing it
immediately can turn a successful test into a late sender failure. The grace costs no wait when
the server is idle and tolerates scheduling pauses while an exchange finishes. Intentional
outages, negative assertions, deliberate pauses and outer test guards retain their own timing.
The timeout is a failure bound, not a substitute for the planned fake clock. It is also the
assumed worst case delay of any single action, which the rules for concurrent tests in
[`AGENTS.md`](../../AGENTS.md) build on: no maximum time is asserted, timers that must not fire
are set to `OUT_OF_REACH_MILLIS` (10 × `EVENT_TIMEOUT`). The tests that still break these rules are
listed in [`TODO.md`](../../TODO.md).

One baseline/final run on 2026-11-17 in the scheduled x86_64 sandbox (2 available CPUs,
Oracle Java 25.0.5, Node 26.12.1), measured with `/usr/bin/time -v ./mvnw -o clean verify`,
took 62.72 / 75.85 seconds. `ShadedJarIT` rose from 10.34 to 29.83 seconds; its two
`sigtermKeepsFinalShutdownDiagnostic` cases each took about 12.85 seconds after the change.
Both gates passed with identical coverage. These single runs establish the observed cost, not a
stable performance estimate.

The cause, found on 2026-11-22: the collector of that test closed its exchange without response
headers once the child JVM had gone. In the JDK 25 sources (`sun.net.httpserver`),
`ExchangeImpl.close` then only closes the connection; the exchange count of `ServerImpl` drops
only on the `WriteFinished` event that completing a response posts, and `ServerImpl.stop` waits
for a count of zero or the end of its delay. So every stop waited the whole grace (inferred from
the sources, confirmed by the change below). The collector now answers with
`sendResponseHeaders(200, -1)`, which completes an empty response, and the test asserts that
answer on a latch before the stop. With the old handler that assertion fails. One full gate
each before and after, same sandbox (2 CPUs, Temurin 25): `ShadedJarIT` 30.01 to 10.04 seconds,
the two cases 12.80 / 12.81 to 2.79 / 2.85 seconds, the gate 82.5 to 60.7 seconds wall clock.
A test server handler must answer every exchange it receives; one that only closes it costs the
whole grace.

A second way to lose the grace, found on 2026-11-27 in
`OtlpLogDestinationIT.concurrentRequestsUpToTheLimit`: the test closes the sender, whose
`shutdownNow` drops the idle client connections, and then stops its server with
`TestingParameters.stop`. When the stop request finds exchanges still ending or a connection in
`reqConnections`, the server waits; per the JDK 25 sources it checks again only on a
`WriteFinished` event, not when a connection closes. If the dropped connection ends last, the stop
waits all 10 seconds. Read by reflection right before the stop, a slow case showed two exchanges
and one request connection pending; afterwards all were zero and the stop still waited. The
method repeated 25 times in one JVM had four and one such stops in two runs (42.8 s for the
class). Once the sender is closed every post has its answer, so the test now stops that server
with `stop(0)`; 50 repetitions then took 3.4 s, none slower than 1 s (the first, cold one).

One machine, the sandbox above (2 CPUs, AMD EPYC-Milan, OpenJDK 25.0.5). With
`./mvnw -o package -DskipTests` once, then `./mvnw -o failsafe:integration-test failsafe:verify
-Dit.test=OtlpLogDestinationIT` three times, the class took 11.39 / 11.37 / 1.34 seconds before
(`concurrentRequestsUpToTheLimit` 10.65 / 10.63 / 0.62) and 1.40 / 1.52 / 1.48 after (0.66 /
0.61 / 0.63). In a full `./mvnw -o clean verify` before, the class took 0.98 seconds without a
slow stop. The other four methods take 0.02 to 0.35 seconds each; their record counts and
backoffs stay, see [Waste in single tests is removed, margins are not
cut](#waste-in-single-tests-is-removed-margins-are-not-cut).

### Move only redundant server scenarios

The selective move on 2026-11-17 compares the unit suite alone, rather than the combined gate.
[OtlpLogDestinationIT](../../src/test/java/org/sensepitch/edge/OtlpLogDestinationIT.java) and
[ReloadableRequestLoggerIT](../../src/test/java/org/sensepitch/edge/ReloadableRequestLoggerIT.java)
reuse the unit classes as fixtures, preserving assertions, completion bounds and graceful server
teardown. New scenarios belong in the unit classes. No production code or build settings changed.

Measurements used Oracle Java 25.0.5, Node 26.12.1, an x86_64 AMD EPYC-Milan sandbox with two
available CPUs, and `/usr/bin/time -v`. The commands were `./mvnw -o clean test jacoco:report`
and, for each individual exclusion:

```sh
./mvnw -o clean test jacoco:report \
  '-Dtest=Test*,*Test,*Tests,*TestCase,!Class#method'
```

The positive patterns match Surefire's default unit class names; a bare negative pattern also
selects integration classes and invalidates this comparison. Each trial ran 663 unit cases,
without failures, errors, skips or IT cases. CSV comparisons checked line and branch counters per
production class; XML comparisons located changed source lines. The two unchanged baselines ran
664 cases with identical coverage: 5,055/5,326 lines and 1,990/2,220 branches. The individual
results:

| Class | Method | Result |
|---|---|---|
| OTLP | `concurrentRequestsUpToTheLimit` | move |
| OTLP | `breakerSendsOneProbePerBackoff` | move; timestamp branch gain |
| OTLP | `partialBatchesOfThreadsArriveInOneRequest` | retain for cumulative coverage |
| OTLP | `partialBatchesBeyondTheBatchSizeAreSplit` | retain for cumulative coverage |
| OTLP | `agedBatchIsDiscarded` | retain; exclusion missed two sender branches |
| OTLP | `outageLosesNothing` | move |
| OTLP | `concurrentThreads` | move |
| OTLP | `retryAfterIsHonoured` | move; async writer gained one branch |
| Reload | `finishCoversDrainingDestinations` | retain; lost 16 lines, nine branches |
| Reload | `finishedDestinationEndsWhenItsRecordsAgedOut` | move |
| Reload | `disableAndEnableByReload` | move |
| Reload | `removedDestinationDoesNotBlockTheReload` | move; timestamp branch gain |
| Reload | `replacedDestinationSendsItsBacklog` | move; timestamp branch gain |

Removing all eleven individually redundant tests together lost three sender lines and four
branches. Keeping only the split test recovered the lines but still missed one packing branch.
Both packing tests therefore stay: one exercises combining partial batches, the other splitting
beyond the byte limit. The nine exclusions together, and the actual move afterwards (655 unit
cases), produced identical per-class counters and source-level coverage to both baselines.

Coverage variation was inspected rather than subtracted from a loss: the gained oldest-record
comparison is `HttpBatchSender.Post.of` choosing the earliest batch timestamp (lines 110–111),
which depends on batch collection order. The async writer gain is its queue check at line 201.
Both unchanged baseline runs missed these same paths; three isolated exclusions gained the former
and two trials gained the latter. These observations are consistent with timing variation; none of these
gains is counted as an improvement or used to excuse a cumulative loss.

The baseline unit builds took 33.79 and 23.60 seconds; the actual move took 22.75 seconds. OTLP
class times were 13.625 / 3.752 seconds before and 2.461 after; reload class times were 2.632 /
2.247 before and 1.458 after. In the unchanged baselines the concurrency-limit method alone varied
from 10.189 to 0.185 seconds. An HTTP server consuming its teardown grace is a plausible cause of
that ten-second difference, not established by these runs (established and fixed on 2026-11-27,
see [Asynchronous waits share one upper bound](#asynchronous-waits-share-one-upper-bound)). The move reduces work in the unit
phase, but these observations do not establish a stable wall-clock speedup; integration tests
now pay for the nine moved scenarios. The two packing timers and draining-finish retry remain
unit costs for the separate fake-clock task.

The complete `./mvnw -o clean verify` gates passed before and after (86.18 / 77.82 seconds),
including JavaScript, Javadoc, formatting and all coverage checks. Surefire/Failsafe XML showed
664/40 cases before, 655/49 after, with zero failures, errors or skips. Combined coverage remained
5,141/5,326 lines and 2,019/2,220 branches; the posting class rules still pass at 100%. The affected
IT classes cost 0.405 seconds before and 3.349 seconds after (1.619 OTLP, 1.730 reload); all IT
class times summed to 38.283 / 41.152 seconds. These single runs describe the added integration
cost, not a repeatable whole-build saving. Online `./mvnw clean verify` failed before tests both
times because Maven could not write the shared read-only `org/jspecify/jspecify` resolver metadata;
the complete cached offline gates used no skips or exclusions.

### Flaky tests are fixed at the cause

Faster and concurrent runs surfaced three faults that had been there before. None was fixed by a
retry or a wider margin:

- `ProxyShutdownIT` and `ExternalTcpIT` probed a free port, released it, and then started helper
  servers on any port before the proxy bound the probed one. A helper could be given that port:
  `BindException: Address already in use`, seen as a 10 s read timeout. The probe now comes
  after the helpers.
- `CompleteTest` checked at the end of a test that request chunks were released, by their
  reference count. The chunks came from the pooled allocator, and a released pooled buffer can be
  handed out again, also to a test in another thread. 2 failures in 8 parallel runs, none in 25
  after the tracked chunks became unpooled. The cause is inferred from that, not proven.
- The log capture details described above.
- `PlainHttpListenerIT.shutdownClosesBothListeners` sometimes connected after the shutdown. The
  cause was in `Proxy`, not in the probe: the OS accepts on a listener as soon as it is bound,
  before `start` publishes the channel, so a shutdown right after `awaitListening` could find
  `httpServerChannel` still `null` and leave that listener to close later with the accept loop.
  `shutdown` now waits for a `start` still binding (`Proxy.listenersBound`), and a `start` after
  the shutdown binds nothing. Found by reading the code on 2026-11-29; the failure did not
  reproduce on demand, 10 runs under full CPU load passed after the fix. The other tests that
  start the proxy on a thread and stop it had the same race.

### Varying coverage is a race in a test, not JaCoCo

The coverage of the same commit differed between runs (seen 2026-11-24: lines of `AdminServer`,
`IpTraits` and a branch of `AsyncRequestLogWriter`), suspected lost probes of JaCoCo. Checked on
2026-11-28: five unit test runs and three `verify` runs of one commit, line and branch counts of
each `jacoco.xml` compared. The `verify` runs were identical; in the unit test runs one branch
varied, `Proxy.shutdown` reporting "event loop group still running". Its only unit test,
`ShutdownTimeoutTest`, answered the drain wait with `isDone()` right after the loops were told to
stop, so whether the branch ran depended on how fast they ended. The test now waits for the
futures, and a new test holds both outcomes, a loop blocked on a latch of the test or the loops
ended first; four more runs varied in nothing. The lines seen on 2026-11-24 did not vary in any
run; the code and the tests changed since, so their cause stays unknown.

To check again: run `./mvnw test jacoco:report` several times, delete `target/jacoco.exec`
before each run (JaCoCo appends to it, a run without `clean` adds the data of the previous one,
e.g. of the integration tests), keep each `target/site/jacoco/jacoco.xml` and compare `ci`, `cb`
and `mb` per line. A line that varies points to a test whose path depends on timing.

The coverage floor in `pom.xml` was then set exactly to the measured coverage, without a margin,
so that a run taking the other path fails and the nightly and flaky test workflows report it. On
CI that failed main the same day: `DiagnosticLogSink.FirstOccurrences.add` returned
`!contains(key) && add(key)`, and the `false` outcome of `add` happens only when two threads race
for a new key, which `WarnOnceTest` hits on some runs only; with fewer cores CI hit it more
rarely and missed one branch (0.9630 against the floor of 0.9634; found by comparing the
`jacoco.xml` of a failed and a passed CI run from the `build-reports` artifacts, no other line
differed). The method returns the result of `add` now instead of branching on it. Since then the
floor keeps a small safety gap of a few lines and branches below the measured coverage: a red
gate on main for one branch costs more than the gap hides, and the comparison of repeated runs
above still finds such tests. The coverage must
not depend on the host either: `Deflector.deriveServerIpv4Address` covered the "public address
found" or the "none found" line depending on the network interfaces of the machine, which kept
the line floor below the measured value; the lookup is a parameter now and a test covers every
outcome.

### A quick profile, the full gate stays the default

`./mvnw verify -Dfast` skips what does not tell whether the code works: coverage, the Javadoc
build with delombok, and the format check. All tests run and the fat JAR is built. Measured
before the Serenity change: 30.5 s against 38.3 s for the full gate. It is for the inner loop;
before a commit the full `./mvnw verify` runs.

### Excessive tests run nightly

A test that measures the JVM rather than our code is tagged `@Tag("excessive")` and left out of
`./mvnw test` and `verify` (`test.excludedGroups` in `pom.xml`). It runs nightly
([nightly.yml](../../.github/workflows/nightly.yml)) and with `-Dexcessive`, e.g. when working
on performance. Such a test is load sensitive, and a failure among the parallel tests says
little about a change, so it is not part of the gate. It adds no coverage; a scenario only it
covered is ported to a unit test first.

The first is `OtlpAllocationIT`, which bounds the bytes allocated per logged record. It failed
once in a parallel `./mvnw verify` with 357 bytes against the bound of 256, measured normally
120 to 150 (2026-11-16), and passed alone and in the next run. Inferred, not verified: the
warm-up was not enough for the C2 compilation under that load. Moving it out of the unit tests
lost the only test of a URI with a query on the OTLP path; that case is now in
`OtlpLogDestinationTest`.

In `OtlpSlowStartIT`, the loopback server holds the full initial window before answering any
post with 503. Observing the first retry counter increment had allowed a delayed initial post to
arrive during recovery and be counted alongside the probe. The unit test also holds the probe
across another simulated retry interval and counts the posts released by its success.

## Alternatives considered

### Surefire forks

Several test JVMs side by side. Measured with 1, 2, 3, 4 and 8 forks: two forks saved about 2 s,
three nothing, four were slower with JaCoCo, eight much slower. Every JVM repeats about 2 s of
warm-up (class loading, OpenSSL, the crawler lists), and the sum of the test class times went
from 10.8 s to 26.7 s with four forks. Forks also do not help on a machine with one CPU, and they
make the port probes more likely to collide. Not used.

### Deactivating the Serenity listener without changing the tests

Fast, and every test passed, including a test with a deliberately broken step. Reverted, see
above. It is the reason every later change was checked with broken assertions.

### Running the Serenity classes last

A `ClassOrderer`, so the listener would not start recording before the plain tests are done.
Saved under a second: the reports are generated for every test of the plan at the end anyway.
Dropped.

### A Serenity setting that switches the reports off

None was found. An empty `output.formats` is rejected with "No valid output format has been
defined".

### Moving the slow tests to the integration tests

The 27 tests of `OtlpLogDestinationTest` that run against a log server were moved to an `*IT`.
That saved about 4 s in `./mvnw test`, and the combined coverage checked by the gate was
identical. But the unit tests alone lost coverage, lines 95.1 % to 94.5 %, branches 89.8 % to
89.0 %, mostly in `HttpBatchSender`. It was undone, and is the origin of the first rule in
[Purpose and scope](#purpose-and-scope). The later
[selective move](#move-only-redundant-server-scenarios) keeps that rule.

### A mock for the HTTP transport only

Would not make these tests fast. They are slow because they wait on real timers, and isolated
because completions and log lines arrive on other threads. A transport mock changes neither.

### cache2k-testing as the fake clock

`SimulatedClock` of cache2k-testing (2.8-SNAPSHOT, checked 2026-11-21) was compared with
morimekta `testing` and dropped:
- Version 2.x is not published. Maven Central has only 1.1.1.Alpha, from 2018.
- Its API is cache2k's `TimeReference` and `Scheduler`, so it would need adapters both ways.
- Its POM pulls `cache2k-api`, `cache2k-pinpoint`, Mockito and the JUnit APIs without test scope.
- In its non-deterministic mode the clock moves forward by itself after a number of readings,
  and scheduled jobs run late on an executor. That suits cache stress tests, but here the test
  should move the clock.

What it does better: `wrapExecutor` counts the tasks in flight, so a test can wait until the
asynchronous work has settled. With a transport seam the test completes the requests itself,
so this is not needed.

### The Maven daemon

`mvnd` 1.0.2 works with this build without changes, and per-build values such as the version in
the manifest are fresh in every build. It saves 1.5 to 3 s, the start of Maven itself; the test
JVMs are forked as before. Useful for single tests (3.1 s against 4.6 s), not a change to the
build.

### Capturing by instance scope instead of by thread

Planned in [plans/instance-scoped-logging.md](../../plans/instance-scoped-logging.md): loggers as
instance fields owned by a scope of the proxy or component, the capture reads the records of its
scope from any thread, so `LogCapture.ofAllThreads()` and its `@Isolated` go away. Not done,
measured on 2026-11-27 (Ryzen AI 7 PRO 360, 16 threads, `./mvnw -o test -Djacoco.skip`, wall
clock of the Maven run):

| Class | Tests | Time | `@Isolated` because of |
| --- | --- | --- | --- |
| `ConfigFileWatcherTest` | 24 | 0.203 s | the log of all threads |
| `AsyncRequestLogWriterTest` | 13 | 0.028 s | the log of all threads |
| `Log4jOutputTest` | 3 | 0.015 s | Log4j2, stays |
| `LoggingTest` | 2 | 0.003 s | Log4j2, stays |
| `OtlpLogDestinationIT` | 5 | 0.816 s | the log of all threads, integration test |
| `ExternalTcpIT` | 9 | 0.750 s | the log of all threads, integration test |
| `ProxyShutdownIT` | 7 | 0.598 s | the log of all threads, integration test |

The scope would free the first two unit test classes, 0.23 s. All 1064 unit tests took 6.43,
6.57 and 6.32 s, without those two classes (1027 tests) 6.86, 6.33 and 6.45 s: no difference
beyond the noise. The integration tests run one after the other anyway, `@Isolated` costs them
nothing. The refactoring would pass a logger into about 22 classes for clarity only; the waits it
also promised came cheaper with `LogCapture.await` on the per thread capture. The idea is kept in
`NOT-YET.md`.

## Limitations

- The unit test phase is bounded by the CPU of the warm-up and the concurrent classes, see "The
  unit test JVM compiles with C1 only", and by the isolated classes, which run one after the
  other. No unit test waits on real timers any more: `OtlpLogDestinationTest` moved to simulated
  time on 2026-11-23, the timer tests of `ReloadableRequestLoggerTest` on 2026-11-24 and
  2026-11-25 or to `ReloadableRequestLoggerIT`; the class took 0.05 s in a sequential run on
  2026-11-28.
- Parallel execution is checked by repetition, not proven: 10 and 25 green runs in a row. A race
  between tests that needs rarer timing can still be there.
- `LogCapture` only sees the loggers of the proxy. Netty, JUL and other libraries are visible
  with `Log4jCapture` only, which is JVM wide.
- With `-Dserenity.reports` the reports list the tests, but no steps, for any class.
- The numbers are from one machine. On fewer cores the gain of parallel execution shrinks, on one
  core it is zero; the Serenity and single test gains remain.

## Planned improvements

- **A fake clock and a scheduler the test moves forward**, for the tests that wait on real
  timers. Library: morimekta `net.morimekta.utils:testing` 5.7.0 (Maven Central, 2026-06-03),
  `FakeClock` with `ImmediateScheduledExecutor`, which runs due tasks synchronously in the
  thread that ticks, so a test stays single threaded and deterministic. Not its
  `FakeScheduledExecutor`: that runs the tasks on real threads, and its own example sleeps after
  the tick. The production seams take JDK or Netty types (`ScheduledExecutorService`, Netty
  `Ticker`), a test adapts the `FakeClock` to a `Ticker`, so one time drives both. It needs three seams in `HttpBatchSender`: the timer, the clock and the
  transport. A test then completes requests and advances time from its own thread, which makes
  it fast and deterministic, lets it use the per thread log capture, and removes its
  `@Isolated`. This is the largest gain left. A few real tests stay as `*IT` in addition.
  Done for the OTLP destination (2026-11-23): `OtlpOutageBDDTest` and the sender scenarios of
  `OtlpLogDestinationTest` run on the shared `FakeTime` and `FakeLogServer`, the latter
  no longer `@Isolated`. `OtlpLogDestinationIT` checks recovery over real HTTP. Started for
  the reload (2026-11-24): `RequestLoggerFactory.SenderSeams` passes the three seams to the
  `otlp` destinations a `ReloadableRequestLogger` creates, and the age-out of a removed
  destination, moved to `ReloadableRequestLoggerIT` on 2026-11-17 (table above), is back in
  `ReloadableRequestLoggerTest` on simulated time. Completed for reload and factory polling tests
  (2026-11-25): `ReloadableRequestLoggerTest.removedDestinationIsClosed`,
  `ReloadableRequestLoggerTest.finishCoversDrainingDestinations`, and the OTLP cases of
  `RequestLoggerFactoryTest` (no `HttpServer` started there anymore) run on `FakeTime` and
  `FakeLogServer` without `TestingParameters.await` polling. Completed for shutdown timeouts
  (2026-11-26): `ProxyShutdownIT.slowRequestIsAbortedAndStillLogged` and
  `ProxyShutdownIT.unsentRecordsAreReported` drive the connection-drain and log-drain timeouts
  through `Proxy`'s shutdown clock and future-wait seam without real-time sleeps, and
  `awaitListening` in `ProxyShutdownIT`, `ExternalTcpIT` and `PlainHttpListenerIT` uses
  `TestingParameters.EVENT_TIMEOUT`. Completed 2026-11-27: `ConfigFileWatcher` has no timer,
  its test needs no clock; its race is removed, see "Config watcher tests wait on their own
  fixture". Not converted, on purpose: the `MockTicker` users (`CircuitBreakerBDDTest`,
  `TimeoutsTest`, `ResponseTimeoutBDDTest`, `MetricsExpositionTest`) need a ticker only, no
  scheduler; `AsyncRequestLogWriterTest` has no timer, it waits on latches; `ProxyOptionsTest`
  (OTLP with a 1 ms flush) waits for the post as an event and asserts no timing.
- **The Serenity report mode**: make the reports useful, or drop the mode together with the
  byte-buddy agent it needs.

The fake clock work is done; the report mode is in [`NOT-YET.md`](../../NOT-YET.md).
