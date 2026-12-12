package org.sensepitch.edge;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;

/// One `User-Agent` entry of a crawler list read by [DetectCrawler], a file
/// `<operator>/<bot>.yaml`, the operator being the crawler operator, the party responsible for the
/// client that sends the request (`user` for a client a user runs on their own device), see
/// `doc/glossary.md`:
///
/// ```yaml
/// tier: 1
/// types: [preview]
/// info_url: https://developers.facebook.com/docs/sharing/webmasters/web-crawlers/
/// prefix: "facebookexternalhit/"
/// require_asn: 32934
/// ```
///
/// With its crawler operator and bot it is a [KnownCrawler], see [#crawler], admitted by the rule of
/// the lists of the address: `tier` and `types` against [DetectCrawlerConfig]. It needs at least
/// one of `agent`, `prefix`, `fragment` and `regexp`, see [DetectCrawler] for their order.
///
/// @param tier how trustworthy the entry is, 1 the most. Required, at least 1; a missing key is
///   read as 0 and rejected.
/// @param types e.g. `search-engine-crawler`, the vocabulary of the Sensepitch Known Crawlers
///   release where it fits; each a [KnownCrawler#NAME]. Optional.
/// @param infoUrl the documentation of the crawler by its operator, an absolute `http` or `https`
///   URL, key `info_url` like in the release registry. Optional.
/// @param agent the complete `User-Agent`, matched exactly
/// @param prefix the start of the `User-Agent`
/// @param fragment a part of the `User-Agent`, so a crawler is still recognized after a version
///   change. It must contain [#FRAGMENT_SEQUENCE], which lets [DetectCrawler] skip the fragments
///   for the agents of ordinary browsers.
/// @param regexp a Java regular expression found in the `User-Agent`, see
///   [java.util.regex.Matcher#find()]; tried last, against every `User-Agent` no other way
///   matched, so it should be cheap and free of catastrophic backtracking
/// @param verification how else the operator lets a site verify its crawler, e.g. reverse DNS;
///   recorded, not evaluated. Optional, [CrawlerVerification#NONE] when missing.
/// @param requireAsn the autonomous system number the client address must have for the entry to
///   match, at least 1, key `require_asn`: with another or an unknown ASN, e.g. without an ASN
///   database, the entry does not match. Evaluated, unlike `verification`. Optional, `null` for
///   no requirement.
/// @author Jens Wilke
record CrawlerAgent(
    int tier,
    List<String> types,
    @JsonProperty("info_url") String infoUrl,
    String agent,
    String prefix,
    String fragment,
    String regexp,
    CrawlerVerification verification,
    @JsonProperty("require_asn") Long requireAsn) {

  /// Contained in every fragment
  static final String FRAGMENT_SEQUENCE = "http";

  /// The schemes of an [#infoUrl]
  private static final String HTTP = "http";

  private static final String HTTPS = "https";

  /// @throws IllegalArgumentException if the tier is missing or below 1, a type is not a
  ///   [KnownCrawler#NAME], no way to match is given or one is empty, or the fragment does not
  ///   contain [#FRAGMENT_SEQUENCE], or the `info_url` is not an absolute `http` or `https` URL,
  ///   or `require_asn` is below 1
  CrawlerAgent {
    if (tier < 1) {
      throw new IllegalArgumentException("tier is missing or below 1");
    }
    types = types == null ? List.of() : List.copyOf(types);
    for (String type : types) {
      if (!KnownCrawler.NAME.matcher(type).matches()) {
        throw new IllegalArgumentException(
            "type '" + type + "' is not visible ASCII without whitespace, ',' or '/'");
      }
    }
    if (agent == null && prefix == null && fragment == null && regexp == null) {
      throw new IllegalArgumentException("needs agent, prefix, fragment or regexp");
    }
    checkNotEmpty("agent", agent);
    checkNotEmpty("prefix", prefix);
    checkNotEmpty("regexp", regexp);
    if (fragment != null && !fragment.contains(FRAGMENT_SEQUENCE)) {
      throw new IllegalArgumentException("fragment must contain " + FRAGMENT_SEQUENCE);
    }
    if (infoUrl != null && !isHttpUrl(infoUrl)) {
      throw new IllegalArgumentException("info_url '" + infoUrl + "' is no http or https URL");
    }
    verification = verification == null ? CrawlerVerification.NONE : verification;
    if (requireAsn != null && requireAsn < 1) {
      throw new IllegalArgumentException("require_asn " + requireAsn + " is below 1");
    }
  }

  /// Rejects an empty way to match, a helper of the constructor: an empty prefix or regexp would
  /// match every `User-Agent`
  private static void checkNotEmpty(String key, String value) {
    if (value != null && value.isEmpty()) {
      throw new IllegalArgumentException(key + " is empty");
    }
  }

  /// Whether the documentation link can be opened, a helper of the constructor
  private static boolean isHttpUrl(String value) {
    try {
      URI uri = new URI(value);
      String scheme = uri.getScheme();
      return (HTTP.equals(scheme) || HTTPS.equals(scheme)) && uri.getHost() != null;
    } catch (URISyntaxException e) {
      return false;
    }
  }

  /// Whether the client address with the autonomous system number `asn`, `-1` if unknown, meets
  /// the [#requireAsn] of this entry, so the entry may match; for [DetectCrawler]
  boolean acceptsAsn(long asn) {
    return requireAsn == null || requireAsn == asn;
  }

  /// The known crawler of this entry, reported and admitted like a list of the address
  KnownCrawler crawler(String operator, String bot) {
    return new KnownCrawler(operator, bot, tier, types);
  }
}
