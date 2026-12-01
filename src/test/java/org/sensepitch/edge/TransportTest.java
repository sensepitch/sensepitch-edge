package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollChannelOption;
import io.netty.channel.epoll.EpollDatagramChannel;
import io.netty.channel.epoll.EpollServerSocketChannel;
import io.netty.channel.epoll.EpollSocketChannel;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import org.junit.jupiter.api.Test;

/// The choice of [Transport]. The proxy on each transport is tested by the ITs, see
/// `doc/design/transport.md`.
///
/// @author Jens Wilke
class TransportTest {

  /// Netty's switch that makes the native transports unavailable
  private static final String NO_NATIVE = "io.netty.transport.noNative";

  /// The build and the image are Linux x86_64 or aarch64, the native library is shipped for both;
  /// the nightly run of the ITs on NIO switches it off with Netty's property
  @Test
  void epollWhereTheNativeLibraryLoads() {
    boolean forcedNio = Boolean.getBoolean(NO_NATIVE);
    assertThat(Epoll.isAvailable()).isEqualTo(!forcedNio);
    assertThat(Transport.current().epoll()).isEqualTo(!forcedNio);
  }

  /// Needs the native library, so not in the nightly run on NIO
  @Test
  void epollChannelsAndOptions() {
    assumeTrue(Epoll.isAvailable(), "native transport switched off");
    Transport epoll = Transport.select(true);
    assertThat(epoll.epoll()).isTrue();
    assertThat(epoll.serverSocketChannel()).isEqualTo(EpollServerSocketChannel.class);
    assertThat(epoll.socketChannel()).isEqualTo(EpollSocketChannel.class);
    assertThat(epoll.datagramChannel()).isEqualTo(EpollDatagramChannel.class);
    assertThat(epoll.reusePort()).isSameAs(EpollChannelOption.SO_REUSEPORT);
  }

  @Test
  void nioOtherwise() {
    Transport nio = Transport.select(false);
    assertThat(nio.name()).isEqualTo("nio");
    assertThat(nio.epoll()).isFalse();
    assertThat(nio.serverSocketChannel()).isEqualTo(NioServerSocketChannel.class);
    assertThat(nio.socketChannel()).isEqualTo(NioSocketChannel.class);
    assertThat(nio.datagramChannel()).isEqualTo(NioDatagramChannel.class);
    assertThat(nio.reusePort().name()).contains("SO_REUSEPORT");
  }
}
