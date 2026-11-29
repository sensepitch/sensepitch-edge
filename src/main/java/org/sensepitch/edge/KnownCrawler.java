package org.sensepitch.edge;

import java.util.Comparator;
import java.util.List;

/// A known crawler: one list of the
/// [Sensepitch Known Crawlers](https://github.com/sensepitch/sensepitch-known-crawlers) release,
/// the addresses one vendor's crawler uses, see [KnownCrawlerIpLookup]. The `tier` is the one of
/// the zip's `meta.json`, the tier in the `info` file is not used.
///
/// @param vendor who publishes the list, e.g. `example-search`
/// @param listName the name of the list of the vendor, e.g. `crawler`
/// @param tier how trustworthy the list is, 1 the most
/// @param types the `tags` of the release, in registry order, e.g. `search-engine-crawler`
/// @author Jens Wilke
public record KnownCrawler(String vendor, String listName, int tier, List<String> types) {

  /// The order of [ReleasedListsKnownCrawlerIpLookup#allMatches(java.net.InetAddress)], the most relevant first:
  /// tier, then vendor, then list name
  public static final Comparator<KnownCrawler> ORDER =
      Comparator.comparingInt(KnownCrawler::tier)
          .thenComparing(KnownCrawler::vendor)
          .thenComparing(KnownCrawler::listName);

  /// Joins vendor and list name in [#name] and the plain text request log, never part of either,
  /// see [ReleasedListsKnownCrawlerIpLookup]
  public static final String NAME_SEPARATOR = "/";

  public KnownCrawler {
    types = List.copyOf(types);
  }

  /// `<vendor>/<list name>`, how the plain text request log and the tests name the crawler
  public String name() {
    return vendor + NAME_SEPARATOR + listName;
  }
}
