package org.sensepitch.edge;

/// The challenge of the `legacy` scheme, see [DefaultAdmissionTokenGenerator]: the issue time in
/// epoch milliseconds in base 23. It is not authenticated: a client can make one up.
///
/// @author Jens Wilke
public final class TimeBasedChallenge {

  static final int VERIFY_RANGE_MINUTES = 5;
  static final long VERIFY_RANGE = 1000 * 60 * VERIFY_RANGE_MINUTES;
  static final int RADIX = 23;

  private TimeBasedChallenge() {}

  public static String generateChallengeString(long t) {
    return Long.toString(t, RADIX);
  }

  /// Checks whether the challenge is a time less than [#VERIFY_RANGE] away from `now`, in the past
  /// or the future, to avoid prerecorded results.
  ///
  /// @return the time of the challenge, 0 if it is not valid
  public static long verifyChallengeString(String challengeString, long now) {
    if (challengeString.isEmpty() || challengeString.length() > 15) {
      return 0;
    }
    try {
      long t = Long.parseLong(challengeString, RADIX);
      if (Math.abs(now - t) < VERIFY_RANGE) {
        return t;
      }
    } catch (NumberFormatException e) {
      // ignore
    }
    return 0;
  }
}
