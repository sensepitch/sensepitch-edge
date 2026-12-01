package org.sensepitch.edge;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.ThreadLocalRandom;

/// The `v1` scheme: a signed challenge, and an admission token derived from it, so an answer
/// replayed on any node that shares the secret yields the identical token instead of a new one.
/// The difficulty is not part of challenge or token: the receiving site checks the proof against
/// its own target. The requirements behind the format are in `doc/design/admission-replay.md`.
///
/// ```text
/// challenge = prefix time id tag      40 characters, base 62 [0-9A-Za-z]
///   time    = Unix epoch milliseconds, 8 characters
///   id      = 6 random bytes, 9 characters
///   tag     = first 16 bytes of HMAC-SHA256(challenge key, ASCII(prefix time id)), 22 characters
/// token     = prefix time id tag      44 characters
///   prefix time id = the challenge without its tag
///   tag     = first 16 bytes of HMAC-SHA256(token key, ASCII(prefix time id)),
///             26 characters base32hex lowercase [0-9a-v] (RFC 4648 section 7)
/// key       = SHA-256(UTF-8(label "\0" secret)), label "challenge-v1" or "admission-token-v1"
/// ```
///
/// Numbers in base 62 have the most significant digit first and are padded with `0`; base32hex
/// pads the last character with zero bits. The tag covers the text and is compared as text, so a
/// value has exactly one accepted spelling and needs no alphabet check: any other character
/// changes the text the tag was made for. A challenge has a fixed length and ends with its tag,
/// so no character can move between challenge and nonce without breaking it.
///
/// @author Jens Wilke
final class SignedAdmissionTokenGenerator extends AbstractAdmissionTokenGenerator {

  /// The value of `tokenGenerators[].scheme` for this scheme
  static final String SCHEME = "v1";

  static final String CHALLENGE_KEY_LABEL = "challenge-v1";
  static final String TOKEN_KEY_LABEL = "admission-token-v1";

  static final int TIME_CHARS = 8;
  static final int ID_BYTES = 6;
  static final int ID_CHARS = 9;
  static final int TAG_BYTES = 16;
  private static final int CHALLENGE_TAG_CHARS = 22;
  private static final int TOKEN_TAG_CHARS = 26;

  /// Length of the signed part, prefix, time and id, common to challenge and token
  private static final int SIGNED_CHARS = 1 + TIME_CHARS + ID_CHARS;

  /// Length of a challenge
  static final int CHALLENGE_CHARS = SIGNED_CHARS + CHALLENGE_TAG_CHARS;

  /// Length of a token
  static final int TOKEN_CHARS = SIGNED_CHARS + TOKEN_TAG_CHARS;

  private static final int BASE62 = 62;
  private static final BigInteger BIG_BASE62 = BigInteger.valueOf(BASE62);
  private static final int BASE32_BITS = 5;
  private static final char[] BASE32HEX = "0123456789abcdefghijklmnopqrstuv".toCharArray();

  /// A challenge is accepted up to five minutes after its issue time, decided in
  /// `doc/design/admission-replay.md`.
  static final long CHALLENGE_MAX_AGE_MILLIS = 5 * 60 * 1000;

  /// A challenge is accepted at most this far in the future, for clock differences between nodes.
  static final long CHALLENGE_MAX_FUTURE_MILLIS = 30 * 1000;

  private final PrecomputedHmacSha256 challengeMac;
  private final PrecomputedHmacSha256 tokenMac;

  SignedAdmissionTokenGenerator(char prefix, String secret) {
    super(prefix, secret);
    challengeMac = new PrecomputedHmacSha256(deriveKey(CHALLENGE_KEY_LABEL, secret));
    tokenMac = new PrecomputedHmacSha256(deriveKey(TOKEN_KEY_LABEL, secret));
  }

  /// A challenge with a random id; the id only needs to be unique, the tag makes it authentic.
  @Override
  public String newChallenge(long nowMillis) {
    long id = ThreadLocalRandom.current().nextLong() >>> (Long.SIZE - ID_BYTES * Byte.SIZE);
    String signed = prefix() + base62(nowMillis, TIME_CHARS) + base62(id, ID_CHARS);
    return signed + challengeTag(signedBytes(signed));
  }

  /// @return the challenge with its issue time, `null` if it has another length or prefix, a wrong
  ///   tag, or is outside its window. The prefix check matters for generators sharing a secret:
  ///   the tag does not depend on the generator's own prefix.
  @Override
  public VerifiedChallenge verifyChallenge(String challenge, long nowMillis) {
    if (challenge.length() != CHALLENGE_CHARS || challenge.charAt(0) != prefix()) {
      return null;
    }
    byte[] signed = signedBytes(challenge);
    if (signed == null
        || !MessageDigest.isEqual(
            challengeTag(signed).getBytes(StandardCharsets.US_ASCII),
            challenge.substring(SIGNED_CHARS).getBytes(StandardCharsets.US_ASCII))) {
      return null;
    }
    long issued = time(challenge);
    if (nowMillis - issued >= CHALLENGE_MAX_AGE_MILLIS
        || issued - nowMillis > CHALLENGE_MAX_FUTURE_MILLIS) {
      return null;
    }
    return new VerifiedChallenge(issued, challenge);
  }

  /// The challenge without its tag, with the token tag: the same challenge gives the same token,
  /// whatever the nonce, the time of the answer or the node.
  @Override
  public String newAdmission(VerifiedChallenge challenge) {
    String challengeText = challenge.challenge();
    byte[] tag = tokenMac.mac(signedBytes(challengeText));
    StringBuilder token = new StringBuilder(TOKEN_CHARS).append(challengeText, 0, SIGNED_CHARS);
    for (int i = 0; i < TOKEN_TAG_CHARS; i++) {
      token.append(BASE32HEX[base32Digit(tag, i)]);
    }
    return token.toString();
  }

  /// Called on every request with an admission cookie: one HMAC with precomputed key pads, the
  /// tag compared digit by digit without building a string, and a time decode of eight digits.
  @Override
  public long checkAdmission(String token) {
    if (token.length() != TOKEN_CHARS || token.charAt(0) != prefix()) {
      return 0;
    }
    byte[] signed = signedBytes(token);
    if (signed == null) {
      return 0;
    }
    byte[] tag = tokenMac.mac(signed);
    int difference = 0;
    for (int i = 0; i < TOKEN_TAG_CHARS; i++) {
      difference |= BASE32HEX[base32Digit(tag, i)] ^ token.charAt(SIGNED_CHARS + i);
    }
    return difference == 0 ? time(token) : 0;
  }

  /// The ASCII bytes of the signed part, prefix, time and id. A character outside ASCII would be
  /// cut to its low byte and could stand for an ASCII one, a second spelling, so it is refused.
  ///
  /// @return the bytes, `null` if a character is outside ASCII
  private static byte[] signedBytes(String value) {
    byte[] bytes = new byte[SIGNED_CHARS];
    for (int i = 0; i < SIGNED_CHARS; i++) {
      char c = value.charAt(i);
      if (c > Byte.MAX_VALUE) {
        return null;
      }
      bytes[i] = (byte) c;
    }
    return bytes;
  }

  /// The challenge tag in base 62; made once per page and checked once per answer, so the
  /// `BigInteger` division does not matter.
  private String challengeTag(byte[] signed) {
    BigInteger tag = new BigInteger(1, challengeMac.mac(signed), 0, TAG_BYTES);
    char[] chars = new char[CHALLENGE_TAG_CHARS];
    for (int i = CHALLENGE_TAG_CHARS - 1; i >= 0; i--) {
      BigInteger[] quotientAndRemainder = tag.divideAndRemainder(BIG_BASE62);
      chars[i] = DefaultAdmissionTokenGenerator.ALPHABET[quotientAndRemainder[1].intValue()];
      tag = quotientAndRemainder[0];
    }
    return new String(chars);
  }

  /// The base32hex digit at `index` of the first [#TAG_BYTES] of `mac`, read from the two bytes
  /// that hold its five bits; the last digit is padded with zero bits.
  private static int base32Digit(byte[] mac, int index) {
    int bit = index * BASE32_BITS;
    int at = bit >>> 3;
    int next = at + 1 < TAG_BYTES ? mac[at + 1] & 0xff : 0;
    int twoBytes = (mac[at] & 0xff) << Byte.SIZE | next;
    return twoBytes >>> (2 * Byte.SIZE - BASE32_BITS - (bit & 7)) & 0x1f;
  }

  /// @return the base 62 number of `width` digits, most significant first, padded with `0`
  private static String base62(long value, int width) {
    char[] chars = new char[width];
    for (int i = width - 1; i >= 0; i--) {
      chars[i] = DefaultAdmissionTokenGenerator.ALPHABET[(int) (value % BASE62)];
      value /= BASE62;
    }
    return new String(chars);
  }

  /// The time of a value whose tag matched, so its digits are valid.
  private static long time(String value) {
    long millis = 0;
    for (int i = 1; i <= TIME_CHARS; i++) {
      millis = millis * BASE62 + DefaultAdmissionTokenGenerator.digitValue(value.charAt(i));
    }
    return millis;
  }
}
