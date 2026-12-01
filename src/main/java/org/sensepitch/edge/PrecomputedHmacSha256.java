package org.sensepitch.edge;

import java.security.MessageDigest;

/// HMAC-SHA256 with the key pads hashed once, RFC 2104 section 4: "precompute ... intermediate
/// results". A tag then takes two SHA-256 compressions for a message of up to 55 bytes instead of
/// four, and no provider lookup or key setup. The output is the standard HMAC-SHA256.
///
/// It exists for the `v1` admission token, checked on every request: measured 2026-12-01 on an
/// AMD Ryzen AI 7 PRO 360, JDK 25.0.5, a loop of 2 million calls, 111 ns per tag against 315 ns
/// with [Digests#hmacSha256] (`Mac.getInstance` and `init` per call), see
/// `doc/design/admission-replay.md`.
///
/// Thread safe: the two prepared digests are only copied, never updated.
///
/// @author Jens Wilke
final class PrecomputedHmacSha256 {

  /// The SHA-256 block size, RFC 2104 `B`
  private static final int BLOCK_BYTES = 64;

  private static final byte IPAD = 0x36;
  private static final byte OPAD = 0x5c;

  private final MessageDigest inner;
  private final MessageDigest outer;

  /// @param key at most [#BLOCK_BYTES] bytes, e.g. a SHA-256 of the secret
  PrecomputedHmacSha256(byte[] key) {
    byte[] innerPad = new byte[BLOCK_BYTES];
    byte[] outerPad = new byte[BLOCK_BYTES];
    for (int i = 0; i < BLOCK_BYTES; i++) {
      byte k = i < key.length ? key[i] : 0;
      innerPad[i] = (byte) (k ^ IPAD);
      outerPad[i] = (byte) (k ^ OPAD);
    }
    inner = Digests.newSha256();
    inner.update(innerPad);
    outer = Digests.newSha256();
    outer.update(outerPad);
    // fails here, not on a request, if the provider's SHA-256 cannot be copied
    Digests.copy(inner);
  }

  /// @return the 32 bytes of HMAC-SHA256 of the message
  byte[] mac(byte[] message) {
    byte[] innerDigest = Digests.copy(inner).digest(message);
    return Digests.copy(outer).digest(innerDigest);
  }
}
