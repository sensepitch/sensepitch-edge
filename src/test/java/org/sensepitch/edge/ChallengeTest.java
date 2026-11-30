package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.sensepitch.edge.TimeBasedChallenge.generateChallengeString;
import static org.sensepitch.edge.TimeBasedChallenge.verifyChallengeString;

import org.junit.jupiter.api.Test;

/// @author Jens Wilke
public class ChallengeTest {

  @Test
  public void challengeTestValid() {
    String challenge = generateChallengeString();
    assertThat(verifyChallengeString(challenge)).isNotEqualTo(0L);
  }

  @Test
  public void challengeTestInvalid() {
    assertThat(verifyChallengeString("")).isEqualTo(0L);
    assertThat(verifyChallengeString("123")).isEqualTo(0L);
    assertThat(verifyChallengeString("SDkjsdkC")).isEqualTo(0L);
    assertThat(verifyChallengeString("SDkjsdk0aoiewjfoiewjfC")).isEqualTo(0L);
  }

  /// A challenge is accepted while it is less than [TimeBasedChallenge#VERIFY_RANGE] away from
  /// the server time, in the past and in the future, so a prerecorded answer expires
  @Test
  public void challengeIsAcceptedWithinTheVerifyRangeOnly() {
    long now = 1_764_500_000_000L;
    long range = TimeBasedChallenge.VERIFY_RANGE;
    for (long created : new long[] {now, now - range + 1, now + range - 1}) {
      assertThat(verifyChallengeString(generateChallengeString(created), now))
          .as("created %d ms from now", created - now)
          .isEqualTo(created);
    }
    for (long created : new long[] {now - range, now + range, now - 10 * range}) {
      assertThat(verifyChallengeString(generateChallengeString(created), now))
          .as("created %d ms from now", created - now)
          .isZero();
    }
  }

  /// A correct answer does not make an expired challenge valid: with an empty target prefix every
  /// nonce fits, so only the time of the challenge decides
  @Test
  public void answerToAnExpiredChallengeIsRefused() {
    ChallengeGenerationAndVerification verification =
        new ChallengeGenerationAndVerification(new TimeBasedChallenge(), "");
    long expired = System.currentTimeMillis() - 2 * TimeBasedChallenge.VERIFY_RANGE;
    assertThat(verification.verifyChallengeResponse(generateChallengeString(expired), "1"))
        .isZero();
    String current = verification.generateChallenge();
    assertThat(verification.verifyChallengeResponse(current, "1"))
        .isEqualTo(Long.parseLong(current, TimeBasedChallenge.RADIX));
  }

  ChallengeGenerator DUMMY_CHALLENGE_GENERATOR =
      new ChallengeGenerator() {
        @Override
        public String generateChallenge() {
          return "";
        }

        @Override
        public long verifyChallenge(String challenge) {
          return 1;
        }
      };

  @Test
  public void verifyExampleChallenge() {
    String challenge = "m849b8541";
    String nonce = "1658";
    ChallengeGenerationAndVerification challengeHandler =
        new ChallengeGenerationAndVerification(DUMMY_CHALLENGE_GENERATOR, "888");
    assertThat(challengeHandler.verifyChallengeResponse(challenge, nonce)).isEqualTo(1);
  }

  /// A nonce whose hash misses the target prefix is refused, even for a valid challenge.
  /// SHA-256 of `m849b85411659` starts with `a09da3` (computed with Python's `hashlib`).
  @Test
  public void nonceMissingTheTargetIsRefused() {
    ChallengeGenerationAndVerification challengeHandler =
        new ChallengeGenerationAndVerification(DUMMY_CHALLENGE_GENERATOR, "888");
    assertThat(challengeHandler.verifyChallengeResponse("m849b8541", "1659")).isZero();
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
