package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;

import io.netty.channel.local.LocalAddress;
import java.net.InetSocketAddress;
import org.junit.jupiter.api.Test;

/// The match of a path event's peer, see [QuicConnectionHandler#reportedPeer]. The handler itself
/// needs a QUIC connection and is tested over the wire in [QuicListenerIT], the migration in
/// `migratedClientIsSeenWithItsNewAddressOnceValidated`.
///
/// @author Jens Wilke
class QuicConnectionHandlerTest {

  /// 0xBEEB, its bytes swapped are 0xEBBE
  private static final int PORT = 48875;

  private static final int SWAPPED_PORT = 60350;

  private static final InetSocketAddress CURRENT = new InetSocketAddress("127.0.0.2", PORT);

  @Test
  void peerWithTheRealPortIsTheConnectionAddress() {
    assertThat(QuicConnectionHandler.reportedPeer(CURRENT, CURRENT)).isSameAs(CURRENT);
  }

  /// As Netty 4.2.21 reports it on a little-endian machine
  @Test
  void peerWithTheSwappedPortIsTheConnectionAddress() {
    InetSocketAddress reported = new InetSocketAddress("127.0.0.2", SWAPPED_PORT);
    assertThat(QuicConnectionHandler.reportedPeer(reported, CURRENT)).isSameAs(CURRENT);
  }

  @Test
  void anotherPeerIsNotMatched() {
    assertThat(
            QuicConnectionHandler.reportedPeer(new InetSocketAddress("127.0.0.3", PORT), CURRENT))
        .isNull();
    assertThat(
            QuicConnectionHandler.reportedPeer(
                new InetSocketAddress("127.0.0.2", PORT + 1), CURRENT))
        .isNull();
    assertThat(QuicConnectionHandler.reportedPeer(CURRENT, new LocalAddress("not-ip"))).isNull();
  }
}
