package org.sensepitch.edge;

import io.netty.channel.Channel;
import io.netty.handler.codec.quic.QuicStreamChannel;
import java.net.InetSocketAddress;

/// The client connection of a channel of the request pipeline: on the TLS listener the channel
/// itself, on the QUIC listener the [QuicChannel] of the request stream. Every handler that needs
/// the client's address takes it from here, see `doc/design/quic-http3.md`: a stream has no
/// `InetSocketAddress` of its own, and a check like `remoteAddress() instanceof
/// InetSocketAddress` would quietly see no client on a stream, which fails open for the bypass by
/// address.
///
/// @author Jens Wilke
final class ClientConnection {

  private ClientConnection() {}

  /// The channel of the client connection: the [QuicChannel] of a request stream, otherwise the
  /// channel itself; `null` stays `null`
  static Channel of(Channel channel) {
    return channel instanceof QuicStreamChannel stream ? stream.parent() : channel;
  }

  /// The client address, on QUIC the one QUIC validated, see [QuicConnectionHandler]
  ///
  /// @return `null` if the channel has no IP address, e.g. an `EmbeddedChannel` of a test
  static InetSocketAddress remoteAddress(Channel channel) {
    if (channel instanceof QuicStreamChannel stream) {
      return quic(stream).clientAddress();
    }
    return channel.remoteAddress() instanceof InetSocketAddress address ? address : null;
  }

  /// The local address the client reached
  ///
  /// @return `null` if the channel has no IP address
  static InetSocketAddress localAddress(Channel channel) {
    Object address =
        channel instanceof QuicStreamChannel stream
            ? stream.parent().localSocketAddress()
            : channel.localAddress();
    return address instanceof InetSocketAddress socketAddress ? socketAddress : null;
  }

  /// The QUIC connection state of a request stream, `null` on the TLS listener
  static QuicConnectionHandler quic(Channel channel) {
    return channel instanceof QuicStreamChannel stream
        ? QuicConnectionHandler.of(stream.parent())
        : null;
  }
}
