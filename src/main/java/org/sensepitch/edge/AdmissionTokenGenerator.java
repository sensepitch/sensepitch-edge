package org.sensepitch.edge;

/// A scheme of challenge and admission token, configured per prefix in `tokenGenerators`. The
/// generator that issued a challenge verifies it and issues the admission for the answer, so a
/// scheme can derive the admission from the challenge.
///
/// @author Jens Wilke
public interface AdmissionTokenGenerator {

  /// The prefix of the challenges and tokens of this generator, the single character of
  /// `tokenGenerators[].prefix`.
  char prefix();

  /// A new challenge for the challenge page.
  ///
  /// @param nowMillis the current time in epoch milliseconds
  String newChallenge(long nowMillis);

  /// Checks that the challenge was issued by this generator and is recent. The proof of work is
  /// checked by the caller, against the target of the site that receives the answer.
  ///
  /// @param nowMillis the current time in epoch milliseconds
  /// @return the verified challenge, `null` if it is not valid
  VerifiedChallenge verifyChallenge(String challenge, long nowMillis);

  /// Issues the admission for a correct answer to a challenge of this generator.
  ///
  /// @param challenge the result of [#verifyChallenge] of this generator
  String newAdmission(VerifiedChallenge challenge);

  /// Check whether admission is valid. This is done for every incoming request and should be fast.
  ///
  /// @return the creation time of the token in epoch milliseconds if valid, or 0 if invalid
  long checkAdmission(String token);

  /// Authenticates the original token and revisit count of the `admission0` history cookie.
  ///
  /// @return the tag, lowercase hex
  String signHistory(String payload);

  /// Verifies a history tag of [#signHistory] before its token or count is used.
  boolean verifyHistory(String payload, String signature);

  /// A challenge as its generator verified it.
  ///
  /// @param issuedMillis the issue time in epoch milliseconds
  /// @param challenge the challenge as it was verified
  record VerifiedChallenge(long issuedMillis, String challenge) {}
}
