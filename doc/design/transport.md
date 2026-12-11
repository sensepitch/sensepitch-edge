# Netty transport: epoll on Linux, NIO elsewhere

Which Netty transport the proxy runs on, chosen once by
[`Transport`](../../src/main/java/org/sensepitch/edge/Transport.java) and used by every channel:
the listeners of [`Proxy`](../../src/main/java/org/sensepitch/edge/Proxy.java), the UDP sockets of
[`QuicListener`](../../src/main/java/org/sensepitch/edge/QuicListener.java) and the upstream
connections of [`DefaultUpstream`](../../src/main/java/org/sensepitch/edge/DefaultUpstream.java).
This document records why, and what QUIC gets from it; see also
[quic-http3.md](quic-http3.md).

## Purpose and scope

The benchmark of 2026-12-01 (quick mode, NIO, one UDP socket per event loop) put the edge over
HTTP/3 at 31 to 52 % of NGINX and HAProxy, and at 35 to 51 % of its own HTTP/1.1 for 10 KB
responses, which span several datagrams. NGINX and HAProxy send several datagrams of a connection
in one system call (GSO) and receive in batches; Java's NIO has neither. Netty offers both with its
native epoll transport. Bounds: the behaviour stays the same on both transports, only the speed
changes; a platform without the native library keeps running on NIO.

## Design decisions

### Epoll for the whole proxy, not for QUIC alone

Decided by the maintainer on 2026-12-01. An epoll channel can only be registered on an epoll
event loop. The request pipeline of a QUIC stream runs on the loop of its connection, and the
upstream connection of an exchange is registered on the loop of its ingress connection
(`DefaultUpstream`, `Bootstrap.clone(ingress.eventLoop())`), so the upstream channel class must
match the ingress transport. Epoll for the UDP sockets alone would need loops of both kinds and an
upstream channel class per loop. So one transport for everything: `Proxy` picks it once and
passes it to `DefaultUpstream` through `ProxyContext#transport()`.

### Epoll where the native library loads, NIO otherwise

`Transport#current()` takes epoll when `Epoll.isAvailable()`. The jar ships
`netty-transport-native-epoll` for Linux x86_64 and aarch64, the platforms of the image and the
nodes, as for QUIC; the fat JAR grew by 234 KB (25,309,484 to 25,543,396 bytes, 2026-12-01). On
another platform, or with Netty's switch `-Dio.netty.transport.noNative=true` (checked in the
static initializer of `Epoll`, 4.2.21), the proxy runs on NIO as before. The log line `Open SSL:
..., transport: epoll` names the transport. No configuration key: the native transport is the
better one wherever it loads, the switch is the escape hatch.

The nightly workflow runs all tests once with the switch (`./mvnw verify -Dfast
-Dio.netty.transport.noNative=true`), so NIO keeps working; the QUIC native library does not
read the switch.

### The send timeout sees the same progress on both transports

`IngressTimeoutHandler` takes the progress of a large write from
`ChannelOutboundBuffer.currentProgress()`, see its class doc. Read in the 4.2.21 sources on
2026-12-01, not tested on a real socket: the epoll stream channel reports written bytes with
`ChannelOutboundBuffer.removeBytes` (`AbstractEpollStreamChannel.writeBytesMultiple` and
`AbstractEpollChannel.doWriteBytes`), like `NioSocketChannel.doWrite`, and `removeBytes` reports
the progress of a partly written buffer. A test on a real socket would need read pauses shorter
than the timeout, a timing the test rules count as a flake; the unit tests of the timeout run on
`EmbeddedChannel` and do not depend on the transport.

### UDP GRO and GSO for QUIC

On epoll, `QuicListener` sets:

- `EpollChannelOption.UDP_GRO`: the kernel hands the datagrams of one flow that arrived together
  to one read. Netty splits them again (`EpollDatagramChannel`). The receive buffer is a fixed
  64 KiB (`FixedRecvByteBufAllocator`), the most the kernel coalesces; a smaller one would
  truncate the read.
- GSO: `QuicChannelOption.SEGMENTED_DATAGRAM_PACKET_ALLOCATOR` with
  `EpollQuicUtils.newSegmentedAllocator(10)`, so quiche's datagrams of a connection go out in one
  system call with `UDP_SEGMENT` (Netty supports it together with `sendmmsg`), only where
  `EpollDatagramChannel.isSegmentedDatagramPacketSupported()` (it is on the development machine,
  Linux 7.0, 2026-12-01). The 10 segments are a proposal, not measured.
- `SO_REUSEPORT` with `EpollChannelOption.SO_REUSEPORT`, as before with the NIO option.

Batched receive with `recvmmsg` (`EpollChannelOption.MAX_DATAGRAM_PAYLOAD_SIZE`) is not set: it
needs a receive buffer of several datagram slots, and a slot smaller than a GRO batch would
truncate it; GRO already batches the datagrams of a flow.

## Measurements

Quick runs of the benchmark on the development machine (AMD Ryzen AI 7 PRO 360, 16 threads,
Linux 7.0), 2026-12-01, the same commit apart from the transport: NIO
(`performance-test/runs/2026-12-01-153049-benchmark-quick`) and epoll
(`performance-test/runs/2026-12-01-170309-benchmark-quick`), each step once.

- No measurable effect. NGINX and HAProxy, unchanged between the runs, moved by -8 to -16 %
  (median per protocol and proxy, single steps -31 to +16 %), so the machine was not quiet: its
  load average was 12.7 after the second run, another process was busy. The edge relative to the
  mean of NGINX and HAProxy in the same run changed by -4 to +8 % (median per protocol and size),
  single steps -36 to +72 %, both directions.
- So the numbers neither show the gain GSO and GRO should give for 10 KB over HTTP/3 nor rule it
  out. To be measured on a quiet machine, both transports in one run, interleaved step by step,
  e.g. the edge started once with `-Dio.netty.transport.noNative=true`, see `NOT-YET.md`.

## Alternatives considered

- **Epoll for QUIC only**: not possible without loops of both transports, see above.
- **io_uring** (`netty-transport-native-io_uring`, also in Netty 4.2): not tried; epoll is the
  transport Netty's QUIC utilities (`EpollQuicUtils`) are written for.
- **A key to choose the transport**: not added, see "Epoll where the native library loads".

## Limitations

- No `recvmmsg`, see above. No BPF steering of QUIC packets to their socket, see
  [quic-http3.md](quic-http3.md).
- aarch64 and the image are not tested on epoll; the benchmark runs on x86_64.
