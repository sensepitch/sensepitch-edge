package org.sensepitch.edge;

import java.net.InetAddress;

/// Finds the known crawler an address belongs to, for [CombinedIpTraitsLookup], which reports it
/// as [IpTraits#crawler()]. The implementation reads the lists of the Sensepitch Known Crawlers
/// release, [ReleasedListsKnownCrawlerIpLookup]; tests pass a lambda. Immutable.
///
/// @author Jens Wilke
@FunctionalInterface
public interface KnownCrawlerIpLookup {

  /// No lists, no address is a crawler; crawlers are then only detected by their User-Agent. Used
  /// without `ipLookup.knownCrawlers`.
  KnownCrawlerIpLookup EMPTY = address -> null;

  /// @return the known crawler `address` belongs to, `null` if none
  KnownCrawler lookup(InetAddress address);
}
