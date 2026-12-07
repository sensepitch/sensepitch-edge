package org.sensepitch.edge;

import java.util.List;
import lombok.Builder;

/// How [DetectCrawler] recognizes a crawler, by its `User-Agent` or by the known crawler of its
/// address, [IpTraits#crawler()], which needs `ipLookup.knownCrawlers`.
///
/// @param disableBuiltinDatabase disable the crawler database that ships with Sensepitch
/// @param crawlerDirectory a directory with an additional or alternative crawler list, in the
///   layout of the built-in one: one file `<organization>/<bot>.yaml` per entry, see
///   [CrawlerAgent]. Every other file is an error; a missing directory or an invalid entry refuses
///   the start. Read when the configuration is built, it is not watched for changes.
/// @param admittedTierLevel a known crawler of tier 1 up to this tier is admitted. Tier 1 are the
///   most trustworthy lists. At least 1, the default is 1.
/// @param excludeTypes types, e.g. `ai-training-crawler`; a known crawler with any of these types
///   is not admitted. The default is none.
/// @author Jens Wilke
@Builder(toBuilder = true)
public record DetectCrawlerConfig(
    boolean disableBuiltinDatabase,
    String crawlerDirectory,
    int admittedTierLevel,
    List<String> excludeTypes) {

  /// Only the lists of the most trustworthy tier
  static final int DEFAULT_ADMITTED_TIER_LEVEL = 1;

  /// Builder with the defaults preset
  public static Builder builder() {
    return new Builder().admittedTierLevel(DEFAULT_ADMITTED_TIER_LEVEL).excludeTypes(List.of());
  }

  /// Completed by Lombok, which generates everything but [#build()]
  public static class Builder {

    /// @throws IllegalArgumentException if `admittedTierLevel` is below 1 or `excludeTypes` is
    ///   missing
    public DetectCrawlerConfig build() {
      if (admittedTierLevel < 1) {
        throw new IllegalArgumentException("detectCrawler.admittedTierLevel must be at least 1");
      }
      if (excludeTypes == null) {
        throw new IllegalArgumentException("detectCrawler.excludeTypes is missing");
      }
      return new DetectCrawlerConfig(
          disableBuiltinDatabase, crawlerDirectory, admittedTierLevel, List.copyOf(excludeTypes));
    }
  }
}
