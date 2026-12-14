package org.sensepitch.edge;

import java.util.Set;
import java.util.regex.Pattern;
import lombok.Builder;

/// One admission token generator.
///
/// @param prefix mandatory, a single character: it starts the challenges and tokens it issues and
///   selects the generator when one is verified; the prefixes of the entries must differ, see
///   [DeflectorConfig]
/// @param secret mandatory: the secret of the token hash, inline or from a file, see
///   [SecretConfig]
/// @param scheme how challenges and tokens are made: {@value #LEGACY} (default), a challenge of
///   the time and a random token, or {@value SignedAdmissionTokenGenerator#SCHEME}, a signed
///   challenge and a token derived from it, see [SignedAdmissionTokenGenerator]; the
///   `v1` scheme needs a prefix of `[0-9A-Za-z]`
/// @author Jens Wilke
@Builder(toBuilder = true)
public record AdmissionTokenGeneratorConfig(String prefix, SecretConfig secret, String scheme) {

  /// The scheme of [DefaultAdmissionTokenGenerator]
  public static final String LEGACY = "legacy";

  private static final Set<String> SCHEMES = Set.of(LEGACY, SignedAdmissionTokenGenerator.SCHEME);

  /// The start of a prefix of the `v1` scheme
  private static final Pattern V1_PREFIX = Pattern.compile("[0-9A-Za-z]");

  public static AdmissionTokenGeneratorConfig.Builder builder() {
    return new AdmissionTokenGeneratorConfig.Builder().scheme(LEGACY);
  }

  public AdmissionTokenGeneratorConfig {
    if (prefix == null || prefix.isEmpty() || prefix.length() > 1) {
      throw new IllegalArgumentException(
          "tokenGenerators entry needs a single char prefix, e.g. prefix: X");
    }
    if (secret == null) {
      throw new IllegalArgumentException(
          "tokenGenerators entry needs a secret, e.g. secret: {file: /path/to/secret}");
    }
    if (scheme == null || !SCHEMES.contains(scheme)) {
      throw new IllegalArgumentException(
          "tokenGenerators scheme must be "
              + LEGACY
              + " or "
              + SignedAdmissionTokenGenerator.SCHEME);
    }
    if (scheme.equals(SignedAdmissionTokenGenerator.SCHEME)
        && !V1_PREFIX.matcher(prefix).lookingAt()) {
      throw new IllegalArgumentException(
          "tokenGenerators with scheme "
              + SignedAdmissionTokenGenerator.SCHEME
              + " needs a prefix starting with [0-9A-Za-z]");
    }
  }
}
