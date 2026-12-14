package org.sensepitch.edge;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import lombok.Builder;

/// @param detectCrawler the crawler detection of the deflector; must not be set together with
///   `bypass.detectCrawler`, see [Deflector#detectCrawlerConfig]
/// @param hashTargetPrefix the lowercase hex prefix the SHA-256 digest of challenge and nonce must
///   start with, 0 to 64 characters of `[0-9a-f]`; each digit multiplies the work by 16, only the
///   length matters, empty means no work; default is {@value #DEFAULT_CHALLENGE_TARGET_PREFIX},
///   about 65,536 attempts, chosen for under 0.5 s on a 2024 phone, see
///   `doc/design/pow-admission.md`
/// @param powMaxIterations maximum number of iterations for solving the PoW in the browser, default
///   is {@value #DEFAULT_POW_MAX_ITERATIONS}
/// @param tokenGenerators mandatory, at least one: the admission token generators, the first
///   issues the challenges; their prefixes must differ, since the prefix selects the generator that
///   verifies a challenge or token
/// @param admissionMaxAgeMillis maximum age of a granted admission token; an older token is
///   rejected and re-challenged, default is {@value #DEFAULT_ADMISSION_MAX_AGE_MILLIS}
/// @param admissionClockSkewMillis allowance for a token whose creation time lies in the future,
///   for clock skew between issuing and verifying servers, default is {@value
///   #DEFAULT_ADMISSION_CLOCK_SKEW_MILLIS}
/// @author Jens Wilke
@Builder(toBuilder = true)
public record DeflectorConfig(
    String serverIpv4Address,
    BypassConfig bypass,
    NoBypassConfig noBypass,
    DetectCrawlerConfig detectCrawler,
    String hashTargetPrefix,
    int powMaxIterations,
    List<AdmissionTokenGeneratorConfig> tokenGenerators,
    long admissionMaxAgeMillis,
    long admissionClockSkewMillis) {

  public static DeflectorConfig.Builder builder() {
    return new DeflectorConfig.Builder()
        .hashTargetPrefix(DEFAULT_CHALLENGE_TARGET_PREFIX)
        .powMaxIterations(DEFAULT_POW_MAX_ITERATIONS)
        .admissionMaxAgeMillis(DEFAULT_ADMISSION_MAX_AGE_MILLIS)
        .admissionClockSkewMillis(DEFAULT_ADMISSION_CLOCK_SKEW_MILLIS);
  }

  public static final String DEFAULT_CHALLENGE_TARGET_PREFIX = "8888";
  public static final int DEFAULT_POW_MAX_ITERATIONS = 1_000_000;
  public static final long DEFAULT_ADMISSION_MAX_AGE_MILLIS = 5L * 24 * 60 * 60 * 1000;
  public static final long DEFAULT_ADMISSION_CLOCK_SKEW_MILLIS = 5_000;

  /// The form of `hashTargetPrefix`: the browser and the server compare it with a lowercase hex
  /// SHA-256 digest, so any other value could never be solved.
  private static final Pattern HASH_TARGET_PREFIX = Pattern.compile("[0-9a-f]{0,64}");

  /// @throws IllegalArgumentException if the admission maximum age is not positive, the clock
  ///   skew allowance is negative, the hash target prefix is no lowercase hex of at most 64
  ///   digits, no token generator is configured or two token generators have the same prefix
  public DeflectorConfig {
    if (hashTargetPrefix == null || !HASH_TARGET_PREFIX.matcher(hashTargetPrefix).matches()) {
      throw new IllegalArgumentException(
          "hashTargetPrefix must be 0 to 64 lowercase hex digits [0-9a-f]");
    }
    if (admissionMaxAgeMillis <= 0) {
      throw new IllegalArgumentException("admissionMaxAgeMillis must be positive");
    }
    if (admissionClockSkewMillis < 0) {
      throw new IllegalArgumentException("admissionClockSkewMillis must not be negative");
    }
    if (tokenGenerators == null || tokenGenerators.isEmpty()) {
      throw new IllegalArgumentException(
          "deflector needs at least one tokenGenerators entry, the first issues the challenges");
    }
    Map<String, Integer> indexByPrefix = new HashMap<>();
    for (int i = 0; i < tokenGenerators.size(); i++) {
      Integer earlier = indexByPrefix.putIfAbsent(tokenGenerators.get(i).prefix(), i);
      if (earlier != null) {
        throw new IllegalArgumentException(
            "tokenGenerators["
                + i
                + "].prefix is the same as tokenGenerators["
                + earlier
                + "].prefix, the prefix selects the generator");
      }
    }
  }
}
