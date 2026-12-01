# HTTP/3 performance of the edge

Findings of the benchmarks and profiles of the HTTP/3 listener on 2026-12-01: where the edge stands
against its own HTTP/1.1 and against NGINX and HAProxy, where the CPU goes, and which levers are
left. The listener is described in [quic-http3.md](quic-http3.md), the transport in
[transport.md](transport.md), the metrics in [metrics.md](metrics.md); the benchmark and its
profiling switch in [the benchmark README](../../performance-test/benchmark/README.md).

All numbers are from one machine: notebook, AMD Ryzen AI 7 PRO 360 (16 threads), Linux 7.0,
OpenJDK 25.0.5 with ZGC, load generator `shb` (closed loop) on the same machine over loopback,
upstream `nginx-static` in Docker. Each run is named by its directory under
`performance-test/runs/`; the profiled runs are not committed, their flame graphs stayed on the
machine.

## Purpose and scope

Browsers use HTTP/3 when it is announced, so the edge's HTTP/3 should not be the slow path. The
first benchmark showed it far behind: this document records the measurements that followed, so the
next change starts from numbers and not from guesses, and so later runs can be compared. It does
not cover production networks: on loopback there is no loss and no round trip, which is where
HTTP/3 helps (no head of line blocking, fewer round trips at the start, migration). On loopback
HTTP/3 is expected to be slower than HTTP/1.1, for NGINX and HAProxy as well.

## Overview

The reference step: 10 KB responses, request log off, 100 connections, `diligent` times (10 s
warm-up, 10 s measured), only the edge, three repeats, a quiet machine:

| Run | Heap | Upstream keep-alive | h1 req/s | h1 cores | h3 req/s | h3 cores |
|---|---|---|---|---|---|---|
| `2026-12-01-182938-benchmark-diligent` | JVM default (a quarter of the memory) | 1 000 requests | 74,601–76,773 | 7.2 | 35,260–35,672 | 10.1–10.5 |
| `2026-12-01-184242-benchmark-diligent` | 200 MB | 1 000 requests | 68,488–70,635 | 7.9–8.1 | 30,128–30,701 | 10.9–11.0 |
| `2026-12-01-185418-benchmark-diligent` | 200 MB | 1 000 000 requests | 72,594–74,924 | 7.4–7.5 | 28,659–29,829 | 10.4–10.7 |

The edge's HTTP/3 delivers 40 to 47 % of its HTTP/1.1 and needs about three times the CPU per
request (cores per 10 000 req/s: 0.96 over h1, 2.9 over h3 in the first run). The last row is the
benchmark's setup from now on.

Against NGINX and HAProxy only runs on a busy machine exist (quick runs
`2026-12-01-153049-benchmark-quick` and `2026-12-01-170309-benchmark-quick`, the other proxies
moved by -31 to +16 % between them): the edge's HTTP/3 reached 20 to 60 % of theirs, their own
HTTP/3 61 to 97 % of their HTTP/1.1. A run of all three on a quiet machine is open, see "Planned
improvements".

### One UDP socket was one thread

The first smoke run (one UDP socket, NIO) gave 2,844 req/s on 4.0 cores, against 17,862 over
HTTP/1.1 (10 KB, log on, 10 connections, cold JVM). Netty registers each QUIC connection on the
loop of the socket that received it, so all of them shared one thread. One socket per event loop
with `QuicCodecDispatcher`, see [quic-http3.md](quic-http3.md) "One UDP socket per event loop",
gave 6,857 req/s on 12.2 cores in the same smoke step. The profiles show no hand-over of packets
between the loops: every packet was processed on the loop of its socket.

### Epoll made no measurable difference

Quick runs with NIO and with epoll (GSO and GRO for QUIC) on a busy machine: the edge relative to
NGINX and HAProxy changed by -4 to +8 % (medians per protocol and size), within the noise. The
profile explains part of it: GSO bundles the datagrams quiche hands over in one flush, and quiche
hands them over one by one here; segmented sends were 0.2 % of the samples. Details in
[transport.md](transport.md) "Measurements".

### Where the CPU goes

Profiled with async-profiler 4.6 (`itimer`, 10 s, run `2026-12-01-183422-benchmark-diligent`,
default heap, the reference step). Samples per 1 000 requests, each sample counted for the layer
of its innermost frame: HTTP/1.1 10.1, HTTP/3 26.4, 2.6 times. The extra of HTTP/3:

| Layer | h1 | h3 | Extra | Share of the extra |
|---|---|---|---|---|
| quiche, BoringSSL encryption, system calls (native) | 2.0 | 8.9 | +6.9 | 42 % |
| Netty channel and pipeline code | 3.8 | 8.9 | +5.1 | 31 % |
| Netty QUIC, Java side | – | 2.2 | +2.2 | 13 % |
| JDK | 1.7 | 2.7 | +0.9 | 6 % |
| Netty HTTP/3 codec and QPACK | – | 0.7 | +0.7 | 4 % |
| Netty's leak detector (stack traces) | 0.2 | 1.0 | +0.7 | 4 % |

- **The native part is the largest.** A 10 KB response is about eight datagrams, each encrypted,
  plus the acknowledgements; `quiche_conn_send` alone is 14 % of the HTTP/3 CPU, and each datagram
  is one `sendto`. NGINX pays this as well, in C.
- **The pipelines.** A request is a new QUIC stream, and the stream gets a new pipeline of more
  than 25 handlers, about 4 % of the HTTP/3 CPU (`ChannelInitializer`, `addLast`,
  `handlerAdded`); over HTTP/1.1 a keep-alive connection reuses its pipeline. The rest of the
  Netty share is the passes through three pipelines (datagram, connection, stream).
- **The leak detector.** Netty's default level samples one buffer in 128 with a stack trace: about
  4 % over HTTP/3, 2 % over HTTP/1.1, also in production.
- **No single hotspot.** The largest Java frames take 1 to 2 % each.
- With 0 B responses (quick run `2026-12-01-182002-benchmark-quick`) the ratio is 2.2 (9.4 against
  20.9 samples per 1 000 requests); the native share is smaller, the pipeline share the same.
- The JIT compiler still took 7.9 % (h1) and 1.5 % (h3) after 10 s of warm-up, so the h3/h1 ratio
  is, if anything, a little favourable to HTTP/3.

### Allocations

Profiled with `alloc` (run `2026-12-01-191021-benchmark-diligent`, heap 200 MB, the reference
step): HTTP/3 allocates 2.5 times as much per request (47.1 against 19.0 samples per 1 000
requests). The largest differences: `DefaultChannelHandlerContext` 5.08 against 0.59 (the
pipeline per stream, with `ChannelHandler[]`, pending add tasks, attributes and the handler
instances), the headers twice (`DefaultHttp3Headers$Http3Header` 1.91, then `HeaderEntry`,
`AsciiString` and arrays for the `HttpHeaders` of Netty's conversion codec), `DefaultChannelPromise`
1.72 against 0.56. A list iterator of the Prometheus label lookup appeared only over HTTP/3 (2.06):
the same calls as over HTTP/1.1, where the JIT removed the iterator; see [metrics.md](metrics.md).

### Garbage collection

With the JVM's default heap the heap grew to about 5 GB during a step and ZGC ran one cycle: the
GC threads, barriers and allocation slow path were below 1.5 % of the CPU. With the heap fixed at
200 MB (run `2026-12-01-184242-benchmark-diligent`) ZGC ran 27 major and 276 minor cycles in the
10 s over HTTP/1.1, 21 and 236 over HTTP/3, and the rate dropped by about 7 % over HTTP/1.1 and
14 % over HTTP/3: HTTP/3 allocates more per request, so the GC weighs twice as much. The benchmark
runs the edge with 200 MB since, so the results do not depend on the machine's memory.

### Benchmark setup fixes found on the way

- `nginx-static` closed a keep-alive connection after 1 000 requests (NGINX's default
  `keepalive_requests`), so the proxies reconnected about every 1 000 requests (1 301 closes of the
  edge's pool per HTTP/1.1 step); raised to 1 000 000, the edge's HTTP/1.1 rose from about 69 600
  to about 73 700 req/s (heap 200 MB in both).
- The wait for fewer than 200 sockets in `TIME_WAIT` between the steps waited for the edge's own
  upstream connections, closed when it stops (about 235 per step); raised to 2 000.

## Design decisions

### Profile inside the benchmark

Decided by the maintainer on 2026-12-01: profiles are taken in the benchmark's own steps
(`BENCH_ASYNC_PROFILER`), with the same load and setup as the measurements, on a subset of the
matrix. The native libraries are kept on disk during a profiled run, so quiche and BoringSSL
resolve to symbols.

## Limitations

- Loopback, one machine, the load generator next to the proxies: no loss, no round trip, and the
  load generator competes for the CPU. The numbers compare variants, they do not predict a
  production network.
- The comparison with NGINX and HAProxy comes from runs on a busy machine.
- The profile shares are from one step each; they show the order of magnitude.

## Planned improvements

Proposals, with the estimate of their gain over HTTP/3 from the profiles; together about 10 to
15 %, the larger part of the gap to HTTP/1.1 is QUIC itself:

- a lighter pipeline per stream: fewer handlers on a QUIC stream, the per connection objects on
  the QUIC connection (5 to 10 %, plus GC);
- the request built directly from the `Http3Headers`, without the conversion to `HttpHeaders` and
  back (a few %);
- Netty's leak detection off in production, on in the tests (2 to 4 %, also HTTP/1.1);
- fewer metrics per request, see [metrics.md](metrics.md) (about 1 % plus allocations);
- a run of all three proxies on a quiet machine, to know the distance to NGINX and HAProxy.

The entries are in `TODO.md`.
