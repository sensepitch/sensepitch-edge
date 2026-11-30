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
    ListenConfig unset = ListenConfig.DEFAULT;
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
}
