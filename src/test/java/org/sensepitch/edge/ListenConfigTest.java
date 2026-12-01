package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/// Values of [ListenConfig] checked when the record is built. The listeners themselves are in
/// [PlainHttpListenerIT] and the proxy tests.
class ListenConfigTest {

  /// `0` disables the plain HTTP listener, negative values are rejected instead of a bind
  /// failure at startup
  @Test
  void negativeHttpPortIsRejected() {
    assertThat(ListenConfig.builder().httpPort(0).build().httpPort()).isZero();
    assertThatThrownBy(() -> ListenConfig.builder().httpPort(-1).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("httpPort must be >= 0, was: -1");
  }

  /// `0` uses the listener's port; a value outside the TCP port range is rejected
  @Test
  void redirectHttpsPortOutsidePortRangeIsRejected() {
    ListenConfig unset = ListenConfig.builder().build();
    assertThat(unset.redirectHttpsPort()).isZero();
    assertThat(unset.effectiveRedirectHttpsPort()).isEqualTo(ListenConfig.DEFAULT_HTTPS_PORT);
    assertThat(unset.toBuilder().redirectHttpsPort(65535).build().effectiveRedirectHttpsPort())
        .isEqualTo(65535);
    assertThatThrownBy(() -> unset.toBuilder().redirectHttpsPort(-1).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("redirectHttpsPort must be >= 0 and <= 65535, was: -1");
    assertThatThrownBy(() -> unset.toBuilder().redirectHttpsPort(65536).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("redirectHttpsPort must be >= 0 and <= 65535, was: 65536");
  }

  /// Off by default; the UDP port follows `httpsPort` and the advertised port follows the UDP
  /// port, unless set
  @Test
  void quicPortsAreDerivedUnlessSet() {
    QuicConfig defaults = ListenConfig.builder().httpsPort(8443).build().quic();
    assertThat(defaults.enable()).isFalse();
    assertThat(defaults.port()).isEqualTo(8443);
    assertThat(defaults.advertisedPort()).isEqualTo(8443);
    assertThat(defaults.maxConcurrentStreams())
        .isEqualTo(QuicConfig.DEFAULT_MAX_CONCURRENT_STREAMS);
    assertThat(defaults.maxPendingHandshakes())
        .isEqualTo(QuicConfig.DEFAULT_MAX_PENDING_HANDSHAKES);
    assertThat(defaults.handshakeTimeoutSeconds())
        .isEqualTo(QuicConfig.DEFAULT_HANDSHAKE_TIMEOUT_SECONDS);
    QuicConfig port = quicOf(QuicConfig.builder().port(9443));
    assertThat(port.port()).isEqualTo(9443);
    assertThat(port.advertisedPort()).isEqualTo(9443);
    QuicConfig advertised = quicOf(QuicConfig.builder().advertisedPort(443));
    assertThat(advertised.port()).isEqualTo(ListenConfig.DEFAULT_HTTPS_PORT);
    assertThat(advertised.advertisedPort()).isEqualTo(443);
  }

  /// A built record built again is equal, so a dumped configuration loads to the same record
  @Test
  void derivedQuicPortsAreKeptByToBuilder() {
    ListenConfig built = ListenConfig.builder().httpsPort(8443).build();
    assertThat(built.toBuilder().build()).isEqualTo(built);
  }

  @Test
  void quicValuesOutsideTheirRangeAreRejected() {
    assertThatThrownBy(() -> QuicConfig.builder().port(0).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("port must be >= 1 and <= 65535, was: 0");
    assertThatThrownBy(() -> QuicConfig.builder().advertisedPort(65536).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("advertisedPort must be >= 1 and <= 65535, was: 65536");
    assertThatThrownBy(() -> QuicConfig.builder().maxConcurrentStreams(0).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("maxConcurrentStreams must be at least 1, was: 0");
    assertThatThrownBy(() -> QuicConfig.builder().maxPendingHandshakes(0).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("maxPendingHandshakes must be at least 1, was: 0");
    assertThatThrownBy(() -> QuicConfig.builder().handshakeTimeoutSeconds(0).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("handshakeTimeoutSeconds must be at least 1, was: 0");
  }

  private static QuicConfig quicOf(QuicConfig.Builder quic) {
    return ListenConfig.builder().quic(quic.build()).build().quic();
  }
}
