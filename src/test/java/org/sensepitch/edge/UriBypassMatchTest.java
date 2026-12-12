package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.regex.PatternSyntaxException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/// The callers test that a match bypasses, see [DefaultBypassCheckTest] and
/// [ProtectionBypassTest]
///
/// @author Jens Wilke
class UriBypassMatchTest {

  /// PrestaShop's friendly URL of a product image, the example of the README
  static final String PRODUCT_IMAGE_REGEXP = "/[0-9]+(-[\\w-]*)?/[\\w-]+\\.(jpe?g|webp|png|avif)";

  static final String PRODUCT_IMAGE =
      "/1623-large_default/transporter-reiserucksack-266l-travel-pack.jpg";

  private final UriBypassMatch match =
      new UriBypassMatch(List.of("/exact", "/prefix/*"), List.of(PRODUCT_IMAGE_REGEXP));

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/exact",
        "/prefix/",
        "/prefix/more?q=1",
        PRODUCT_IMAGE,
        PRODUCT_IMAGE + "?v=3",
        PRODUCT_IMAGE + "?",
        "/7-home_default/x.webp",
        "/7-Large_Default-2x/x.avif",
        "/7/x.jpeg"
      })
  void matches(String uri) {
    assertThat(match.matches(uri)).isTrue();
  }

  /// The regexp must match the whole path, so neither a script in front nor an extension behind
  /// passes; the path is not decoded, an encoded character does not match
  @ParameterizedTest
  @ValueSource(
      strings = {
        "/",
        "/exact?q=1",
        "/prefix",
        "/index.php/x.jpg",
        "/1623-large_default/x.jpg.php",
        "/1623-large_default/x.jpg/more",
        "/1623-large_default/x%2ejpg",
        "/x" + PRODUCT_IMAGE,
        "/index.php?img=" + PRODUCT_IMAGE
      })
  void doesNotMatch(String uri) {
    assertThat(match.matches(uri)).isFalse();
  }

  @Test
  void nothingConfigured() {
    assertThat(new UriBypassMatch(null, null).matches(PRODUCT_IMAGE)).isFalse();
  }

  @Test
  void suffixIsNotSupported() {
    assertThatThrownBy(() -> new UriBypassMatch(List.of("*.png"), null))
        .isInstanceOf(UnsupportedOperationException.class)
        .hasMessageContaining("uriRegexps");
  }

  @Test
  void invalidRegexpIsRefused() {
    assertThatThrownBy(() -> new UriBypassMatch(null, List.of("/(unclosed")))
        .isInstanceOf(PatternSyntaxException.class);
  }
}
