package org.sensepitch.edge;

import io.netty.channel.ChannelOption;
import io.netty.channel.IoHandlerFactory;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollChannelOption;
import io.netty.channel.epoll.EpollDatagramChannel;
import io.netty.channel.epoll.EpollIoHandler;
import io.netty.channel.epoll.EpollServerSocketChannel;
import io.netty.channel.epoll.EpollSocketChannel;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.ServerSocketChannel;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioChannelOption;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import java.net.StandardSocketOptions;

/// The Netty transport of the proxy: epoll on Linux when its native library loads, NIO otherwise,
/// see [#current()] and `doc/design/transport.md`. All channels of the proxy use it, the
/// listeners and the upstream connections, which are registered on the event loop of their
/// ingress connection, so they must be of the same transport.
///
/// @param name for the log, `epoll` or `nio`
/// @param ioHandlerFactory creates the I/O handlers of the event loops
/// @param reusePort the option `SO_REUSEPORT` of a datagram channel, see [QuicListener]
/// @param epoll whether the transport is epoll, which offers UDP GRO and GSO to QUIC
/// @author Jens Wilke
public record Transport(
    String name,
    IoHandlerFactory ioHandlerFactory,
    Class<? extends ServerSocketChannel> serverSocketChannel,
    Class<? extends SocketChannel> socketChannel,
    Class<? extends DatagramChannel> datagramChannel,
    ChannelOption<Boolean> reusePort,
    boolean epoll) {

  /// The transport of the JDK, on every platform
  public static Transport nio() {
    return new Transport(
        "nio",
        NioIoHandler.newFactory(),
        NioServerSocketChannel.class,
        NioSocketChannel.class,
        NioDatagramChannel.class,
        NioChannelOption.of(StandardSocketOptions.SO_REUSEPORT),
        false);
  }

  /// The native transport of Linux, only where [Epoll#isAvailable()]
  static Transport epollTransport() {
    return new Transport(
        "epoll",
        EpollIoHandler.newFactory(),
        EpollServerSocketChannel.class,
        EpollSocketChannel.class,
        EpollDatagramChannel.class,
        EpollChannelOption.SO_REUSEPORT,
        true);
  }

  /// Epoll if its native library loads, the jars ship it for Linux x86_64 and aarch64, otherwise
  /// NIO. Netty's system property `io.netty.transport.noNative=true` makes epoll unavailable, so
  /// it forces NIO.
  public static Transport current() {
    return select(Epoll.isAvailable());
  }

  /// The choice of [#current()], for the test of both outcomes
  static Transport select(boolean epollAvailable) {
    return epollAvailable ? epollTransport() : nio();
  }
}
