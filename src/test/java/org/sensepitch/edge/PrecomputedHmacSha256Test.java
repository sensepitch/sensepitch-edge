package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/// [PrecomputedHmacSha256] gives the standard HMAC-SHA256 of [Digests#hmacSha256], around the
/// SHA-256 block boundaries: 55 bytes are the most that fit one block with the padding.
class PrecomputedHmacSha256Test {

  @ParameterizedTest
  @ValueSource(ints = {0, 18, 55, 56, 64, 100})
  void equalsTheStandardHmac(int length) {
    byte[] key = Digests.sha256("key".getBytes());
    byte[] message = new byte[length];
    for (int i = 0; i < length; i++) {
      message[i] = (byte) i;
    }
    PrecomputedHmacSha256 mac = new PrecomputedHmacSha256(key);
    assertThat(mac.mac(message)).isEqualTo(Digests.hmacSha256(key, message));
    assertThat(mac.mac(message))
        .as("the prepared state is not consumed")
        .isEqualTo(mac.mac(message));
  }
}
