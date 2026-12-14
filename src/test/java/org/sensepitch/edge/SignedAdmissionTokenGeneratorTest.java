package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.sensepitch.edge.SignedAdmissionTokenGenerator.CHALLENGE_MAX_AGE_MILLIS;
import static org.sensepitch.edge.SignedAdmissionTokenGenerator.CHALLENGE_MAX_FUTURE_MILLIS;

import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpVersion;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.sensepitch.edge.AdmissionTokenGenerator.VerifiedChallenge;

/// The `v1` scheme, see [SignedAdmissionTokenGenerator]. The vectors were computed once with
/// Python's `hmac`, `hashlib` and `base64` (base32hex) and a base 62 encoder of its own, from the
/// layout in the class doc, independently of the edge code. A vector that fails means tokens in
/// browsers or challenges on open pages are no longer accepted.
class SignedAdmissionTokenGeneratorTest {

  static final String SECRET = "secret";

  /// Issue time of the vectors, 2025-11-30T00:00:00Z
  static final long ISSUED = 1_764_460_800_000L;

  /// Challenge of prefix `V`, secret `secret`, issued at [#ISSUED], id `0x010203040506`
  static final String CHALLENGE = "V0V3zFhRI00JVb3WII0TH6XeQE7UcDNdkXeTDF8O";

  /// The token of [#CHALLENGE]: the challenge without its tag and the token tag
  static final String TOKEN = "V0V3zFhRI00JVb3WIIietgdfjf4593jefhtv1083v03o";

  /// A token of prefix `V`, secret `secret`, created at [#ISSUED], id `0xffffffffffff`, the
  /// largest id
  static final String TOKEN_WITH_LARGEST_ID = "V0V3zFhRI1HvWXNAa7ftel0np9r6ccslja2dls75ni5k";

  /// History of [#TOKEN] with three revisits, signed with the `admission0` key
  static final String TOKEN_HISTORY =
      TOKEN + ".3.5cbd4f016c597db7b75ba17447a1545137ee3aed360967581811a20587b45491";

  private final SignedAdmissionTokenGenerator v = new SignedAdmissionTokenGenerator('V', SECRET);

  @Test
  void vectorsAreAccepted() {
    VerifiedChallenge challenge = v.verifyChallenge(CHALLENGE, ISSUED);
    assertThat(challenge.issuedMillis()).isEqualTo(ISSUED);
    assertThat(v.newAdmission(challenge)).isEqualTo(TOKEN);
    assertThat(v.checkAdmission(TOKEN)).isEqualTo(ISSUED);
    assertThat(v.checkAdmission(TOKEN_WITH_LARGEST_ID)).isEqualTo(ISSUED);
  }

  /// The same challenge yields the same token, also on another generator with the same prefix and
  /// secret, e.g. another node; two challenges of the same millisecond yield different tokens.
  @Test
  void tokenIsDerivedFromTheChallenge() {
    String challenge = v.newChallenge(ISSUED);
    assertThat(challenge).hasSize(SignedAdmissionTokenGenerator.CHALLENGE_CHARS);
    SignedAdmissionTokenGenerator otherNode = new SignedAdmissionTokenGenerator('V', SECRET);
    String token = v.newAdmission(v.verifyChallenge(challenge, ISSUED));
    assertThat(token).hasSize(SignedAdmissionTokenGenerator.TOKEN_CHARS);
    assertThat(otherNode.newAdmission(otherNode.verifyChallenge(challenge, ISSUED + 1_000)))
        .isEqualTo(token);
    assertThat(v.checkAdmission(token)).isEqualTo(ISSUED);
    String sameMillisecond = v.newChallenge(ISSUED);
    assertThat(sameMillisecond).isNotEqualTo(challenge);
    assertThat(v.newAdmission(v.verifyChallenge(sameMillisecond, ISSUED))).isNotEqualTo(token);
  }

  /// Five minutes in the past and 30 s in the future, at the boundaries.
  @Test
  void challengeIsAcceptedInItsWindowOnly() {
    assertThat(v.verifyChallenge(CHALLENGE, ISSUED + CHALLENGE_MAX_AGE_MILLIS - 1)).isNotNull();
    assertThat(v.verifyChallenge(CHALLENGE, ISSUED + CHALLENGE_MAX_AGE_MILLIS)).isNull();
    assertThat(v.verifyChallenge(CHALLENGE, ISSUED - CHALLENGE_MAX_FUTURE_MILLIS)).isNotNull();
    assertThat(v.verifyChallenge(CHALLENGE, ISSUED - CHALLENGE_MAX_FUTURE_MILLIS - 1)).isNull();
  }

  /// Every change of the text of a challenge or token is refused: the tag covers the text, so
  /// there is no other spelling, not even another case or a character outside the alphabet.
  @ParameterizedTest
  @ValueSource(
      strings = {
        "trailingData",
        "truncated",
        "outsideAlphabet",
        "nonAscii",
        "nonAsciiCutToAscii",
        "upperCase",
        "damagedTime",
        "damagedId",
        "damagedTag"
      })
  void alteredValueIsRefused(String kind) {
    String challenge = alter(kind, CHALLENGE);
    String token = alter(kind, TOKEN);
    assertThat(v.verifyChallenge(challenge, ISSUED)).as(challenge).isNull();
    assertThat(v.checkAdmission(token)).as(token).isZero();
  }

  private static String alter(String kind, String value) {
    int last = value.length() - 1;
    return switch (kind) {
      case "trailingData" -> value + "A";
      case "truncated" -> value.substring(0, last);
      case "outsideAlphabet" -> value.substring(0, last) + "~";
      case "nonAscii" -> value.substring(0, last) + "\u00e9";
      // U+0100 above an ASCII character has the same low byte
      case "nonAsciiCutToAscii" ->
          value.substring(0, 2) + (char) (value.charAt(2) + 0x100) + value.substring(3);
      case "upperCase" -> value.toUpperCase();
      case "damagedTime" -> replaceAt(value, 2);
      case "damagedId" -> replaceAt(value, 12);
      default -> replaceAt(value, last);
    };
  }

  /// @return the value with another alphanumeric character at the index
  private static String replaceAt(String value, int index) {
    char replacement = value.charAt(index) == 'a' ? 'b' : 'a';
    return value.substring(0, index) + replacement + value.substring(index + 1);
  }

  /// Another prefix, also with the same secret, or another secret is refused, and a challenge is
  /// no token and the reverse, since their keys differ.
  @Test
  void otherGeneratorOrPurposeIsRefused() {
    SignedAdmissionTokenGenerator sameSecret = new SignedAdmissionTokenGenerator('W', SECRET);
    assertThat(sameSecret.verifyChallenge(CHALLENGE, ISSUED)).isNull();
    assertThat(sameSecret.checkAdmission(TOKEN)).isZero();
    assertThat(new SignedAdmissionTokenGenerator('V', "other").checkAdmission(TOKEN)).isZero();
    assertThat(v.verifyChallenge(TOKEN, ISSUED)).isNull();
    assertThat(v.checkAdmission(CHALLENGE)).isZero();
  }

  /// A history of a `v1` token is read through the production entry point.
  @Test
  void historyVectorIsVerified() {
    Deflector deflector =
        new Deflector(
            DeflectorConfig.builder()
                .serverIpv4Address("127.0.0.1")
                .tokenGenerators(List.of(config("V", "v1")))
                .build(),
            new ConfigFiles());
    HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/");
    request.headers().set(HttpHeaderNames.COOKIE, "admission0=" + TOKEN_HISTORY);
    Deflector.AdmissionCheck check = deflector.checkAdmissionCookie(request, ISSUED);
    assertThat(check.history()).isEqualTo(new Deflector.History(TOKEN, 3));
  }

  @Test
  void schemeOfTheConfiguration() {
    assertThat(
            AdmissionTokenGeneratorConfig.builder()
                .prefix("X")
                .secret(SecretConfig.builder().value(SECRET).build())
                .build()
                .scheme())
        .isEqualTo(AdmissionTokenGeneratorConfig.LEGACY);
    assertThat(config("V", "v1").scheme()).isEqualTo(SignedAdmissionTokenGenerator.SCHEME);
    assertThatThrownBy(() -> config("V", "v2"))
        .hasMessage("tokenGenerators scheme must be legacy or v1");
    assertThatThrownBy(() -> config("-", "v1"))
        .hasMessage("tokenGenerators with scheme v1 needs a prefix starting with [0-9A-Za-z]");
    assertThatThrownBy(() -> config("V", null))
        .hasMessage("tokenGenerators scheme must be legacy or v1");
  }

  /// Every scheme needs a prefix of a single character, which selects the generator; a longer
  /// one is refused rather than silently cut to its first character.
  @ParameterizedTest
  @ValueSource(strings = {"legacy", "v1"})
  void prefixIsOneCharacter(String scheme) {
    for (String prefix : new String[] {null, "", "Vx"}) {
      assertThatThrownBy(() -> config(prefix, scheme))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("tokenGenerators entry needs a single char prefix, e.g. prefix: X");
    }
    assertThat(config("V", scheme).prefix()).isEqualTo("V");
  }

  static AdmissionTokenGeneratorConfig config(String prefix, String scheme) {
    return AdmissionTokenGeneratorConfig.builder()
        .prefix(prefix)
        .secret(SecretConfig.builder().value(SECRET).build())
        .scheme(scheme)
        .build();
  }
}
