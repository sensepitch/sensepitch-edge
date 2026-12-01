# Benchmark 2026-12-01-185418-benchmark-diligent

Mode `diligent`, commit `e35bb5a-dirty`, edge `0.1-20261201.094923-e35bb5a`, AMD Ryzen AI 7 PRO 360 w/ Radeon 880M (16 cores), KDE neon User Edition, kernel 7.0.0-42-generic, openjdk version "25.0.5" 2026-10-20 LTS, NGINX 1.29.0, HAProxy 3.2.27-24d5d8c, shb sha256:92254d9ea095.

req/s: median of the repeats, the range in parentheses. Latencies in ms, medians. CPU: the middle of the measurement.

## HTTP/1.1 (h1)

| Proxy | Size | Log | Conns | req/s | p50 | p90 | p99 | p99.9 | Errors | Machine busy | Proxy cores | Cores per 10k req/s |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| edge | 10kb | off | 100 | 73,651 (72,594–74,924) | 1.21 | 2.45 | 4.19 | 6.88 | 0 | 89 % | 7.5 | 1.02 |

Edge relative to the others over h1, req/s medians:

| Size | Log | Conns | edge / nginx | edge / haproxy |
| --- | --- | --- | --- | --- |
| 10kb | off | 100 | - | - |

## HTTP/3 (h3)

| Proxy | Size | Log | Conns | req/s | p50 | p90 | p99 | p99.9 | Errors | Machine busy | Proxy cores | Cores per 10k req/s |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| edge | 10kb | off | 100 | 29,330 (28,659–29,829) | 2.51 | 6.50 | 12.87 | 22.97 | 0 | 95 % | 10.6 | 3.60 |

Edge relative to the others over h3, req/s medians:

| Size | Log | Conns | edge / nginx | edge / haproxy |
| --- | --- | --- | --- | --- |
| 10kb | off | 100 | - | - |

## The edge over HTTP/3 relative to HTTP/1.1

req/s medians:

| Size | Log | Conns | edge h3 / h1 |
| --- | --- | --- | --- |
| 10kb | off | 100 | 40% |
