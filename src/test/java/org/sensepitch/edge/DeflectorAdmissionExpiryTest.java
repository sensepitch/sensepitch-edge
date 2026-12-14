package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.sensepitch.edge.DefaultAdmissionTokenGenerator.MILLIS_START_TIME;
import static org.sensepitch.edge.DefaultAdmissionTokenGenerator.MIXED_BYTES;
import static org.sensepitch.edge.DefaultAdmissionTokenGenerator.calculateTimeChars;
import static org.sensepitch.edge.DefaultAdmissionTokenGenerator.encodeChecksum;
import static org.sensepitch.edge.DefaultAdmissionTokenGenerator.encodeUniqueId;

import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpVersion;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/// Server-side expiry of granted admission tokens. Tokens are built with a controlled creation
/// time (the [AdmissionChecksumBDDTest] pattern) and checked against a supplied `nowMillis`, so
/// the age and clock-skew boundaries are exact without real time. Each boundary is checked for
/// a token of the `legacy` scheme, prefix `X`, and of the `v1` scheme, prefix `V`, see
/// [SignedAdmissionTokenGenerator].
class DeflectorAdmissionExpiryTest {

  /// The token scheme of a parameterized test
  enum Format {
    LEGACY,
    V1
  }

  private static final String SECRET = "secret";
  private static final long NOW_SECONDS = 123_456_789L;
  private static final long CREATION_MILLIS = NOW_SECONDS * 1000 + MILLIS_START_TIME;
  private static final long MAX_AGE = DeflectorConfig.DEFAULT_ADMISSION_MAX_AGE_MILLIS;
  private static final long SKEW = DeflectorConfig.DEFAULT_ADMISSION_CLOCK_SKEW_MILLIS;

  @Test
  void builderAppliesDefaults() {
    DeflectorConfig defaults = withGenerator().build();
    assertThat(defaults.admissionMaxAgeMillis()).isEqualTo(MAX_AGE);
    assertThat(defaults.admissionClockSkewMillis()).isEqualTo(SKEW);
    assertThat(defaults.hashTargetPrefix()).isEqualTo("8888");
  }

  @Test
  void admissionMaxAgeMustBePositive() {
    assertThatThrownBy(() -> withGenerator().admissionMaxAgeMillis(0).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("admissionMaxAgeMillis must be positive");
    assertThatThrownBy(() -> withGenerator().admissionMaxAgeMillis(-1).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("admissionMaxAgeMillis must be positive");
  }

  /// The browser and the server compare the target with a lowercase hex digest, so any other
  /// value could never be solved; one with a `'` would also break the script literal of the page.
  @ParameterizedTest
  @ValueSource(strings = {"ABC", "xyz", "8'", "8 "})
  void hashTargetPrefixMustBeLowercaseHex(String target) {
    assertThatThrownBy(() -> withGenerator().hashTargetPrefix(target).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("hashTargetPrefix must be 0 to 64 lowercase hex digits [0-9a-f]");
  }

  @Test
  void hashTargetPrefixLengthAndAbsence() {
    String digits64 = "0123456789abcdef".repeat(4);
    assertThat(withGenerator().hashTargetPrefix("").build().hashTargetPrefix()).isEmpty();
    assertThat(withGenerator().hashTargetPrefix(digits64).build().hashTargetPrefix())
        .isEqualTo(digits64);
    assertThatThrownBy(() -> withGenerator().hashTargetPrefix(digits64 + "0").build())
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> withGenerator().hashTargetPrefix(null).build())
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void admissionClockSkewMustNotBeNegative() {
    assertThatThrownBy(() -> withGenerator().admissionClockSkewMillis(-1).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("admissionClockSkewMillis must not be negative");
  }

  /// The prefix selects the generator that verifies a challenge or token, so two entries with the
  /// same one would replace each other, across both schemes.
  @Test
  void tokenGeneratorPrefixesMustDiffer() {
    AdmissionTokenGeneratorConfig legacyX = generator("X", AdmissionTokenGeneratorConfig.LEGACY);
    AdmissionTokenGeneratorConfig v1V = generator("V", SignedAdmissionTokenGenerator.SCHEME);
    assertThatThrownBy(
            () ->
                DeflectorConfig.builder()
                    .tokenGenerators(
                        List.of(v1V, legacyX, generator("X", SignedAdmissionTokenGenerator.SCHEME)))
                    .build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "tokenGenerators[2].prefix is the same as tokenGenerators[1].prefix,"
                + " the prefix selects the generator")
        .hasMessageNotContaining(SECRET);
    List<AdmissionTokenGeneratorConfig> distinct =
        List.of(v1V, legacyX, generator("x", AdmissionTokenGeneratorConfig.LEGACY));
    assertThat(DeflectorConfig.builder().tokenGenerators(distinct).build().tokenGenerators())
        .isEqualTo(distinct);
  }

  /// Without a generator no challenge can be issued, a missing list failed with a
  /// `NullPointerException` when the deflector was built.
  @Test
  void tokenGeneratorIsMandatory() {
    String expected =
        "deflector needs at least one tokenGenerators entry, the first issues the challenges";
    assertThatThrownBy(() -> DeflectorConfig.builder().build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(expected);
    assertThatThrownBy(() -> DeflectorConfig.builder().tokenGenerators(List.of()).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(expected);
  }

  /// A builder with one generator, for the tests of the other values
  private static DeflectorConfig.Builder withGenerator() {
    return DeflectorConfig.builder()
        .tokenGenerators(List.of(generator("X", AdmissionTokenGeneratorConfig.LEGACY)));
  }

  private static AdmissionTokenGeneratorConfig generator(String prefix, String scheme) {
    return AdmissionTokenGeneratorConfig.builder()
        .prefix(prefix)
        .scheme(scheme)
        .secret(SecretConfig.builder().value(SECRET).build())
        .build();
  }

  @Test
  void noCookieIsRejected() {
    Deflector deflector = newDeflector();
    HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/");
    assertThat(deflector.checkAdmissionCookie(request, CREATION_MILLIS).accepted()).isFalse();
    assertThat(request.headers().contains(Deflector.ADMISSION_TOKEN_HEADER)).isFalse();
  }

  @Test
  void otherCookieIsRejected() {
    Deflector deflector = newDeflector();
    HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/");
    request.headers().set(HttpHeaderNames.COOKIE, "other=value");
    assertThat(deflector.checkAdmissionCookie(request, CREATION_MILLIS).accepted()).isFalse();
    assertThat(request.headers().contains(Deflector.ADMISSION_TOKEN_HEADER)).isFalse();
  }

  @Test
  void emptyTokenIsRejected() {
    Deflector deflector = newDeflector();
    assertRejected(deflector, "", CREATION_MILLIS);
  }

  @Test
  void unknownPrefixIsRejected() {
    Deflector deflector = newDeflector();
    assertRejected(deflector, "Z", CREATION_MILLIS);
  }

  @Test
  void malformedTokenIsRejected() {
    Deflector deflector = newDeflector();
    assertRejected(deflector, "Xforged", CREATION_MILLIS);
  }

  @ParameterizedTest
  @EnumSource(Format.class)
  void recentAdmissionIsAccepted(Format format) {
    Deflector deflector = newDeflector();
    assertAccepted(deflector, createToken(format), CREATION_MILLIS + 1_000);
  }

  @ParameterizedTest
  @EnumSource(Format.class)
  void tokenAtMaxAgeBoundaryIsAccepted(Format format) {
    Deflector deflector = newDeflector();
    assertAccepted(deflector, createToken(format), CREATION_MILLIS + MAX_AGE);
  }

  @ParameterizedTest
  @EnumSource(Format.class)
  void tokenJustPastMaxAgeIsRejected(Format format) {
    Deflector deflector = newDeflector();
    assertRejected(deflector, createToken(format), CREATION_MILLIS + MAX_AGE + 1);
  }

  @ParameterizedTest
  @EnumSource(Format.class)
  void tokenAtSkewBoundaryIsAccepted(Format format) {
    Deflector deflector = newDeflector();
    assertAccepted(deflector, createToken(format), CREATION_MILLIS - SKEW);
  }

  @ParameterizedTest
  @EnumSource(Format.class)
  void tokenTooFarInFutureIsRejected(Format format) {
    Deflector deflector = newDeflector();
    assertRejected(deflector, createToken(format), CREATION_MILLIS - SKEW - 1);
  }

  /// A token with a damaged tag or checksum is refused at an age that would be accepted.
  @ParameterizedTest
  @EnumSource(Format.class)
  void damagedTagIsRejected(Format format) {
    Deflector deflector = newDeflector();
    String token = createToken(format);
    char last = token.charAt(token.length() - 1);
    String damaged = token.substring(0, token.length() - 1) + (last == 'A' ? 'B' : 'A');
    assertRejected(deflector, damaged, CREATION_MILLIS + 1_000);
  }

  /// The scheme belongs to the prefix: a `v1` token named after the legacy generator `X` is
  /// refused, as is a token with data after it.
  @Test
  void tokenOfAnotherSchemeIsRejected() {
    Deflector deflector = newDeflector();
    String valid = createToken(Format.V1);
    assertRejected(deflector, 'X' + valid.substring(1), CREATION_MILLIS);
    assertRejected(deflector, valid + "A", CREATION_MILLIS);
    assertAccepted(deflector, valid, CREATION_MILLIS);
  }

  private static Deflector newDeflector() {
    return new Deflector(
        DeflectorConfig.builder()
            .serverIpv4Address("127.0.0.1")
            .tokenGenerators(
                List.of(
                    AdmissionTokenGeneratorConfig.builder()
                        .prefix("X")
                        .secret(SecretConfig.builder().value(SECRET).build())
                        .build(),
                    SignedAdmissionTokenGeneratorTest.config(
                        "V", SignedAdmissionTokenGenerator.SCHEME)))
            .build(),
        new ConfigFiles());
  }

  private static HttpRequest requestWithCookie(String cookieValue) {
    HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/");
    request.headers().set(HttpHeaderNames.COOKIE, Deflector.TOKEN_COOKIE_NAME + "=" + cookieValue);
    return request;
  }

  private static void assertAccepted(Deflector deflector, String token, long nowMillis) {
    HttpRequest request = requestWithCookie(token);
    assertThat(deflector.checkAdmissionCookie(request, nowMillis).accepted()).isTrue();
    assertThat(request.headers().get(Deflector.ADMISSION_TOKEN_HEADER)).isEqualTo(token);
  }

  private static void assertRejected(Deflector deflector, String cookieValue, long nowMillis) {
    HttpRequest request = requestWithCookie(cookieValue);
    assertThat(deflector.checkAdmissionCookie(request, nowMillis).accepted()).isFalse();
    assertThat(request.headers().contains(Deflector.ADMISSION_TOKEN_HEADER)).isFalse();
  }

  /// A valid token of the format created at [#CREATION_MILLIS].
  private static String createToken(Format format) {
    return format == Format.LEGACY ? createToken(NOW_SECONDS) : newVersion1Token();
  }

  /// A `v1` token created at [#CREATION_MILLIS], through its challenge.
  private static String newVersion1Token() {
    SignedAdmissionTokenGenerator v1 = new SignedAdmissionTokenGenerator('V', SECRET);
    return v1.newAdmission(v1.verifyChallenge(v1.newChallenge(CREATION_MILLIS), CREATION_MILLIS));
  }

  /// Builds a token with the given 32-bit seconds value, like [AdmissionChecksumBDDTest].
  private static String createToken(long seconds) {
    byte[] mixed = ByteBuffer.allocate(MIXED_BYTES).putInt(0).array();
    String uniqueId = calculateTimeChars(seconds) + encodeUniqueId(mixed);
    byte[] hash = Digests.sha256((uniqueId + SECRET).getBytes(StandardCharsets.ISO_8859_1));
    return 'X' + uniqueId + encodeChecksum(hash);
  }
}
