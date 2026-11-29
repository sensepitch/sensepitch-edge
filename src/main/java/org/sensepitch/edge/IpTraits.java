package org.sensepitch.edge;

/// What the IP lookup found for a client address, see [IpTraitsLookup]. Only the lookup result:
/// what follows from it, e.g. whether a crawler address may bypass the protection, is decided by
/// the consumer, see [DetectCrawler]. [IpTraitsHandler] sends the traits to the upstream as
/// separate headers.
///
/// @param asn autonomous system number, `-1` if unknown
/// @param isoCountry ISO country code, `null` if unknown
/// @param crawler the most relevant known crawler whose list of the Sensepitch Known Crawlers
///   release holds the address, the first in [KnownCrawler#ORDER]; `null` if it matches none
/// @author Jens Wilke
/// @see com.maxmind.geoip2.record.Traits
@lombok.Builder(builderClassName = "Builder")
public record IpTraits(long asn, String isoCountry, KnownCrawler crawler) {

  /// Nothing known about the address
  public static final IpTraits EMPTY = builder().build();

  public boolean isAsnKnown() {
    return asn >= 0;
  }

  /// Completed by Lombok, presets the unknown ASN
  public static class Builder {
    private long asn = -1;
  }
}
