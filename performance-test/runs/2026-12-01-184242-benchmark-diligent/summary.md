# Benchmark 2026-12-01-184242-benchmark-diligent

Mode `diligent`, commit `e35bb5a-dirty`, edge `0.1-20261201.094923-e35bb5a`, AMD Ryzen AI 7 PRO 360 w/ Radeon 880M (16 cores), KDE neon User Edition, kernel 7.0.0-42-generic, openjdk version "25.0.5" 2026-10-20 LTS, NGINX 1.29.0, HAProxy 3.2.27-24d5d8c, shb sha256:92254d9ea095.

req/s: median of the repeats, the range in parentheses. Latencies in ms, medians. CPU: the middle of the measurement.

## HTTP/1.1 (h1)

| Proxy | Size | Log | Conns | req/s | p50 | p90 | p99 | p99.9 | Errors | Machine busy | Proxy cores | Cores per 10k req/s |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| edge | 10kb | off | 100 | 70,021 (68,488–70,635) | 1.25 | 2.58 | 4.68 | 8.16 | 0 | 91 % | 8.0 | 1.15 |

Edge relative to the others over h1, req/s medians:

| Size | Log | Conns | edge / nginx | edge / haproxy |
| --- | --- | --- | --- | --- |
| 10kb | off | 100 | - | - |

## HTTP/3 (h3)

| Proxy | Size | Log | Conns | req/s | p50 | p90 | p99 | p99.9 | Errors | Machine busy | Proxy cores | Cores per 10k req/s |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| edge | 10kb | off | 100 | 30,601 (30,128–30,701) | 2.40 | 6.11 | 11.84 | 19.36 | 0 | 97 % | 10.9 | 3.59 |

Edge relative to the others over h3, req/s medians:

| Size | Log | Conns | edge / nginx | edge / haproxy |
| --- | --- | --- | --- | --- |
| 10kb | off | 100 | - | - |

## The edge over HTTP/3 relative to HTTP/1.1

req/s medians:

| Size | Log | Conns | edge h3 / h1 |
| --- | --- | --- | --- |
| 10kb | off | 100 | 44% |
