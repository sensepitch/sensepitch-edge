package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.sensepitch.edge.TimeBasedChallenge.generateChallengeString;
import static org.sensepitch.edge.TimeBasedChallenge.verifyChallengeString;

import org.junit.jupiter.api.Test;

/// @author Jens Wilke
public class ChallengeTest {

  private static final long NOW = 1_764_500_000_000L;

  @Test
  public void challengeTestValid() {
    String challenge = generateChallengeString(NOW);
    assertThat(verifyChallengeString(challenge, NOW)).isEqualTo(NOW);
  }

  @Test
  public void challengeTestInvalid() {
    assertThat(verifyChallengeString("", NOW)).isEqualTo(0L);
    assertThat(verifyChallengeString("123", NOW)).isEqualTo(0L);
    assertThat(verifyChallengeString("SDkjsdkC", NOW)).isEqualTo(0L);
    assertThat(verifyChallengeString("SDkjsdk0aoiewjfoiewjfC", NOW)).isEqualTo(0L);
  }

  /// A challenge is accepted while it is less than [TimeBasedChallenge#VERIFY_RANGE] away from
  /// the server time, in the past and in the future, so a prerecorded answer expires
  @Test
  public void challengeIsAcceptedWithinTheVerifyRangeOnly() {
    long range = TimeBasedChallenge.VERIFY_RANGE;
    for (long created : new long[] {NOW, NOW - range + 1, NOW + range - 1}) {
      assertThat(verifyChallengeString(generateChallengeString(created), NOW))
          .as("created %d ms from now", created - NOW)
          .isEqualTo(created);
    }
    for (long created : new long[] {NOW - range, NOW + range, NOW - 10 * range}) {
      assertThat(verifyChallengeString(generateChallengeString(created), NOW))
          .as("created %d ms from now", created - NOW)
          .isZero();
    }
  }

  /// SHA-256 of `m849b85411658` starts with `888`.
  @Test
  public void verifyExampleChallenge() {
    assertThat(Deflector.proofMatches("888", "m849b8541", "1658")).isTrue();
  }

  /// A nonce whose hash misses the target prefix is refused.
  /// SHA-256 of `m849b85411659` starts with `a09da3` (computed with Python's `hashlib`).
  @Test
  public void nonceMissingTheTargetIsRefused() {
    assertThat(Deflector.proofMatches("888", "m849b8541", "1659")).isFalse();
  }

  /// The challenge files are served over TLS and BoringSSL needs the plaintext in direct memory, so
  /// caching them in a heap buffer would copy the content into a fresh direct buffer on every
  /// response, see `SslHandler.wrap()` and the comment in [ResourceFiles].
  @Test
  public void challengeFilesAreCachedDirect() {
    ResourceFiles files = new ResourceFiles("challenge/files/");
    assertThat(files.getFileNames()).isNotEmpty();
    for (String name : files.getFileNames()) {
      assertThat(files.getFile(name).buf().isDirect()).as("%s is cached direct", name).isTrue();
    }
  }
}
