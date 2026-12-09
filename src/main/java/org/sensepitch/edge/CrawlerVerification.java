package org.sensepitch.edge;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.regex.Pattern;

/// The ways besides the `User-Agent` by which the crawler operator lets a site verify that a
/// request comes from its crawler, as its documentation states them; the `verification` of a
/// [CrawlerAgent]:
///
/// ```yaml
/// verification:
///   reverse_dns: [yandex.ru, yandex.net, yandex.com]
///   web_bot_auth: "https://crawler.exa.ai"
///   header: CRAWLER-IDENT
/// ```
///
/// Nothing evaluates it yet: it records what a later verification of a `User-Agent` match needs,
/// so that needs no new research of the documentation. A crawler with a public IP list has no
/// entry here, it belongs in the release, see `doc/design/crawler-detection.md`. The keys are
/// snake case like those of the release registry.
///
/// @param reverseDns the host name suffixes of forward-confirmed reverse DNS: the host name of the
///   address ends with one of them, a whole label, and resolves back to the address. Lowercase
///   DNS names without a leading dot; optional.
/// @param webBotAuth the `Signature-Agent` of Web Bot Auth (HTTP message signatures, RFC 9421),
///   an `https` origin; its keys are at
///   `<origin>/.well-known/http-message-signatures-directory`. Optional.
/// @param header the name of a request header that carries an ident arranged with the operator,
///   e.g. `CRAWLER-IDENT` of MJ12bot. Optional.
/// @author Jens Wilke
record CrawlerVerification(
    @JsonProperty("reverse_dns") List<String> reverseDns,
    @JsonProperty("web_bot_auth") String webBotAuth,
    String header) {

  /// An entry without a documented way of verification
  static final CrawlerVerification NONE = new CrawlerVerification(null, null, null);

  /// A lowercase DNS name, labels of letters, digits and inner hyphens, at least two of them
  private static final Pattern DNS_SUFFIX =
      Pattern.compile("[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)+");

  /// A header name, a `token` of RFC 9110
  private static final Pattern HEADER_NAME = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");

  private static final String HTTPS = "https";

  /// @throws IllegalArgumentException for a suffix that is not a lowercase DNS name, a
  ///   `web_bot_auth` that is not an `https` origin or a header that is not a header name
  CrawlerVerification {
    reverseDns = reverseDns == null ? List.of() : List.copyOf(reverseDns);
    for (String suffix : reverseDns) {
      if (!DNS_SUFFIX.matcher(suffix).matches()) {
        throw new IllegalArgumentException(
            "reverse_dns suffix '" + suffix + "' is not a lowercase DNS name without leading dot");
      }
    }
    if (webBotAuth != null && !isHttpsOrigin(webBotAuth)) {
      throw new IllegalArgumentException("web_bot_auth '" + webBotAuth + "' is no https origin");
    }
    if (header != null && !HEADER_NAME.matcher(header).matches()) {
      throw new IllegalArgumentException("header '" + header + "' is no header name");
    }
  }

  /// Whether the `Signature-Agent` value is an origin, so the key directory can be found below it;
  /// a helper of the constructor
  private static boolean isHttpsOrigin(String value) {
    try {
      URI uri = new URI(value);
      return uri.getHost() != null
          && new URI(HTTPS, null, uri.getHost(), uri.getPort(), null, null, null)
              .toString()
              .equals(value);
    } catch (URISyntaxException e) {
      return false;
    }
  }
}
