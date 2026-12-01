package org.sensepitch.edge;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/// What the schemes of [AdmissionTokenGenerator] share: the prefix and the `admission0` history
/// signature, which is the same for every scheme, so a history survives a change of scheme.
///
/// @author Jens Wilke
abstract class AbstractAdmissionTokenGenerator implements AdmissionTokenGenerator {

  /// Label of the key of the `admission0` history, see [#deriveKey]
  static final String HISTORY_KEY_LABEL = "admission0";

  private final char prefix;
  private final byte[] historyKey;

  AbstractAdmissionTokenGenerator(char prefix, String secret) {
    this.prefix = prefix;
    historyKey = deriveKey(HISTORY_KEY_LABEL, secret);
  }

  /// A key for one purpose, so a tag of one cannot be presented as a tag of another: SHA-256 over
  /// the UTF-8 bytes of `label`, a zero character and the secret.
  static byte[] deriveKey(String label, String secret) {
    return Digests.sha256((label + "\0" + secret).getBytes(StandardCharsets.UTF_8));
  }

  @Override
  public char prefix() {
    return prefix;
  }

  @Override
  public String signHistory(String payload) {
    return HexFormat.of()
        .formatHex(Digests.hmacSha256(historyKey, payload.getBytes(StandardCharsets.UTF_8)));
  }

  @Override
  public boolean verifyHistory(String payload, String signature) {
    return MessageDigest.isEqual(
        signHistory(payload).getBytes(StandardCharsets.US_ASCII),
        signature.getBytes(StandardCharsets.US_ASCII));
  }
}
