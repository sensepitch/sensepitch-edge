package org.sensepitch.edge;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.FixedRecvByteBufAllocator;
import io.netty.channel.epoll.EpollChannelOption;
import io.netty.channel.epoll.EpollDatagramChannel;
import io.netty.handler.codec.http3.DefaultHttp3SettingsFrame;
import io.netty.handler.codec.http3.Http3;
import io.netty.handler.codec.http3.Http3ServerConnectionHandler;
import io.netty.handler.codec.http3.Http3Settings;
import io.netty.handler.codec.quic.EpollQuicUtils;
import io.netty.handler.codec.quic.QuicChannel;
import io.netty.handler.codec.quic.QuicChannelOption;
import io.netty.handler.codec.quic.QuicCodecDispatcher;
import io.netty.handler.codec.quic.QuicConnectionIdGenerator;
import io.netty.handler.codec.quic.QuicServerCodecBuilder;
import io.netty.handler.codec.quic.QuicSslContext;
import io.netty.handler.codec.quic.QuicSslContextBuilder;
import io.netty.util.Mapping;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/// The UDP listener of HTTP/3 over QUIC, see [QuicConfig] and `doc/design/quic-http3.md`. Each
/// QUIC connection gets a [QuicConnectionHandler], the [TrackIngressConnectionsHandler] of the
/// proxy and Netty's HTTP/3 connection handler, which runs `requestStreamHandler` on every
/// request stream; the proxy builds the request pipeline there, see [Proxy#addHttpHandlers].
///
/// The flow control windows and the stream limit are set here, Netty's defaults are 0, which
/// admits no request. The idle timeout is [ConnectionConfig#receiveTimeoutSeconds()], the wait
/// for the next request on a keep-alive TCP connection, one meaning on both transports. No Retry:
/// no token handler is set, see the design document.
///
/// The listener binds one UDP socket per event loop on the same port, with `SO_REUSEPORT`: Netty
/// registers each new connection on the loop of the socket that received its first packet, so one
/// socket would run every QUIC connection on one thread. The kernel picks the socket by the
/// address of the client, which changes when the client migrates; Netty's [QuicCodecDispatcher],
/// shared by the sockets, encodes the socket in the connection IDs the edge issues and hands every
/// packet to the codec of its connection. See "One UDP socket per event loop" in the design
/// document.
///
/// @author Jens Wilke
final class QuicListener {

  private static final ProxyLogger LOG = ProxyLogger.get(QuicListener.class);

  /// The flow control window of a connection in bytes, as in Netty's HTTP/3 example: how much a
  /// client may send before the edge read it
  static final long INITIAL_MAX_DATA = 10_000_000;

  /// The flow control window of a request stream in bytes, as in Netty's HTTP/3 example
  static final long INITIAL_MAX_STREAM_DATA = 1_000_000;

  /// The receive buffer of a socket with UDP GRO, the most the kernel coalesces into one read
  static final int MAX_GRO_READ = 65_536;

  /// The datagrams of a connection sent in one GSO send at most, a proposal, not measured
  static final int GSO_SEGMENTS = 10;

  /// The UDP sockets, one per event loop
  private final List<Channel> channels;

  /// Cleared by [#stopAccepting()], read by every new connection
  private final AtomicBoolean accepting;

  private QuicListener(List<Channel> channels, AtomicBoolean accepting) {
    this.channels = channels;
    this.accepting = accepting;
  }

  /// Binds the listener on `address` and [QuicConfig#port()], one socket per event loop
  ///
  /// @param transport the transport of `group`; on epoll the sockets use UDP GRO and GSO
  /// @param sockets the number of sockets, the event loops of `group`; each bind takes the next
  ///   loop of the group
  /// @param hostToContext selects the QUIC context by server name, read on every handshake, so a
  ///   reload applies to the next one
  /// @param requestStreamHandler a sharable handler that sets up the pipeline of a request stream
  static QuicListener bind(
      EventLoopGroup group,
      Transport transport,
      int sockets,
      String address,
      QuicConfig quic,
      ConnectionConfig connection,
      ProxyMetrics metrics,
      Mapping<String, QuicSslContext> hostToContext,
      TrackIngressConnectionsHandler trackIngressConnections,
      ChannelHandler requestStreamHandler)
      throws InterruptedException {
    AtomicInteger pendingHandshakes = new AtomicInteger();
    AtomicBoolean accepting = new AtomicBoolean(true);
    // the header limits of the TLS listener: the request line is in the pseudo headers
    Http3Settings settings =
        Http3Settings.defaultSettings()
            .maxFieldSectionSize(connection.maxInitialLineLength() + connection.maxHeaderSize());
    QuicSslContext sslContext = QuicSslContextBuilder.buildForServerWithSni(hostToContext);
    ChannelInitializer<QuicChannel> connectionHandlers =
        new ChannelInitializer<>() {
          @Override
          protected void initChannel(QuicChannel ch) {
            ch.pipeline()
                .addLast(
                    new QuicConnectionHandler(quic, metrics, pendingHandshakes, accepting::get),
                    trackIngressConnections,
                    new Http3ServerConnectionHandler(
                        requestStreamHandler,
                        null,
                        null,
                        new DefaultHttp3SettingsFrame(settings),
                        true));
          }
        };
    // GSO, several datagrams of a connection in one send, where the kernel supports it
    boolean gso = transport.epoll() && EpollDatagramChannel.isSegmentedDatagramPacketSupported();
    // shared by the sockets of the port, see the class doc
    QuicCodecDispatcher dispatcher =
        new QuicCodecDispatcher() {
          @Override
          protected void initChannel(
              Channel channel, int localConnectionIdLength, QuicConnectionIdGenerator ids) {
            channel
                .pipeline()
                .addLast(
                    codec(quic, connection, sslContext, connectionHandlers, gso)
                        .localConnectionIdLength(localConnectionIdLength)
                        .connectionIdAddressGenerator(ids)
                        .build());
          }
        };
    InetSocketAddress bindAddress = new InetSocketAddress(address, quic.port());
    Bootstrap bootstrap =
        new Bootstrap()
            .group(group)
            .channel(transport.datagramChannel())
            .option(transport.reusePort(), true)
            .handler(dispatcher);
    if (transport.epoll()) {
      // a read takes the datagrams of a flow the kernel coalesced, up to 64 KiB; a smaller buffer
      // would truncate them
      bootstrap
          .option(EpollChannelOption.UDP_GRO, true)
          .option(ChannelOption.RECVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(MAX_GRO_READ));
    }
    List<Channel> channels = new ArrayList<>();
    for (int i = 0; i < sockets; i++) {
      channels.add(bootstrap.bind(bindAddress).sync().channel());
    }
    LOG.info(
        "Proxy listening for HTTP/3 over QUIC on UDP "
            + address
            + ":"
            + quic.port()
            + ", sockets "
            + sockets);
    return new QuicListener(List.copyOf(channels), accepting);
  }

  /// The codec of one socket, all but the connection IDs, which the dispatcher sets, a helper of
  /// [#bind]
  private static QuicServerCodecBuilder codec(
      QuicConfig quic,
      ConnectionConfig connection,
      QuicSslContext sslContext,
      ChannelHandler connectionHandlers,
      boolean gso) {
    QuicServerCodecBuilder builder = Http3.newQuicServerCodecBuilder();
    if (gso) {
      builder.option(
          QuicChannelOption.SEGMENTED_DATAGRAM_PACKET_ALLOCATOR,
          EpollQuicUtils.newSegmentedAllocator(GSO_SEGMENTS));
    }
    return builder
        .sslContext(sslContext)
        .maxIdleTimeout(connection.receiveTimeoutSeconds(), TimeUnit.SECONDS)
        .initialMaxData(INITIAL_MAX_DATA)
        .initialMaxStreamDataBidirectionalLocal(INITIAL_MAX_STREAM_DATA)
        .initialMaxStreamDataBidirectionalRemote(INITIAL_MAX_STREAM_DATA)
        .initialMaxStreamsBidirectional(quic.maxConcurrentStreams())
        .handler(connectionHandlers);
  }

  /// Closes new connections at once, the open ones keep their socket until they drained, see
  /// [Proxy#shutdown()]: closing the socket would end them abruptly
  void stopAccepting() {
    accepting.set(false);
  }

  /// Closes the sockets and with them the connections left
  void close() {
    channels.forEach(channel -> channel.close().syncUninterruptibly());
  }

  /// The number of sockets bound, for tests
  int sockets() {
    return channels.size();
  }
}
