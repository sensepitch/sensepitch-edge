package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/// The built values and rejected values of [KnownCrawlersConfig]. The admission of a known crawler
/// is configured in [DetectCrawlerConfig], see [DetectCrawlerConfigTest].
///
/// @author Jens Wilke
class KnownCrawlersConfigTest {

  static final String DIRECTORY = "/var/lib/sensepitch/known-crawlers";

  @Test
  void builtValues() {
    KnownCrawlersConfig config = KnownCrawlersConfig.builder().directory(DIRECTORY).build();
    assertThat(config.directory()).isEqualTo(DIRECTORY);
    assertThat(config.toBuilder().build()).isEqualTo(config);
  }

  @Test
  void directoryIsRequired() {
    assertThatThrownBy(() -> KnownCrawlersConfig.builder().build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "ipLookup.knownCrawlers.directory is missing; to download the release, omit"
                + " ipLookup.knownCrawlers and set process.scratchDirectory");
  }
}
