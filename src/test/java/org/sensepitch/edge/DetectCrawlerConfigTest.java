package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/// The defaults, built values and rejected values of [DetectCrawlerConfig]
///
/// @author Jens Wilke
class DetectCrawlerConfigTest {

  @Test
  void defaults() {
    DetectCrawlerConfig config = DetectCrawlerConfig.builder().build();
    assertThat(config.disableBuiltinDatabase()).isFalse();
    assertThat(config.crawlerDirectory()).isNull();
    assertThat(config.admittedTierLevel()).isEqualTo(1);
    assertThat(config.excludeTypes()).isEmpty();
  }

  /// The types are copied, so a later change of the given list does not change the configuration
  @Test
  void builtValues() {
    List<String> types = new ArrayList<>(List.of("ai-training-crawler"));
    DetectCrawlerConfig config =
        DetectCrawlerConfig.builder().admittedTierLevel(3).excludeTypes(types).build();
    types.add("cdn");
    assertThat(config.admittedTierLevel()).isEqualTo(3);
    assertThat(config.excludeTypes()).containsExactly("ai-training-crawler");
    assertThat(config.toBuilder().build()).isEqualTo(config);
  }

  @Test
  void tierLevelBelowOneIsRejected() {
    assertThatThrownBy(() -> DetectCrawlerConfig.builder().admittedTierLevel(0).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("detectCrawler.admittedTierLevel must be at least 1");
  }

  /// `null` is not read as no types
  @Test
  void missingExcludeTypesAreRejected() {
    assertThatThrownBy(() -> DetectCrawlerConfig.builder().excludeTypes(null).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("detectCrawler.excludeTypes is missing");
  }
}
