package org.sensepitch.edge;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.util.AttributeKey;
import java.net.InetSocketAddress;
import java.util.List;

/// Looks up the [IpTraits] of the client address once per connection (on QUIC once per IP address
/// of the connection, see [QuicConnectionHandler#ipTraits(IpTraitsLookup)]) and sends them to the
/// upstream, each in its own header, so the upstream and the request log need not parse a
/// combined value. The headers a client sends with these names are removed, so no client can
/// pretend to have traits, e.g. to pass as a crawler. Other handlers read the traits from the
/// connection, see [#ipTraits(Channel)]. The headers stay on the HTTP request of the exchange, for
/// the request log; [UpstreamHeadersConfig] may leave groups of them out of the request that goes
/// upstream.
///
/// @author Jens Wilke
public class IpTraitsHandler extends ChannelInboundHandlerAdapter {

  public static final String COUNTRY_HEADER = SensepitchHeaders.PREFIX + "Country";
  public static final String ASN_HEADER = SensepitchHeaders.PREFIX + "Asn";
  public static final String CRAWLER_VENDOR_HEADER = SensepitchHeaders.PREFIX + "Crawler-Vendor";
  public static final String CRAWLER_LIST_HEADER = SensepitchHeaders.PREFIX + "Crawler-List";
  public static final String CRAWLER_TIER_HEADER = SensepitchHeaders.PREFIX + "Crawler-Tier";

  /// The types of the known crawler, a comma separated list in the order of the release
  public static final String CRAWLER_TYPES_HEADER = SensepitchHeaders.PREFIX + "Crawler-Types";

  /// How the known crawler was recognized, the `CrawlerMatch` label: `ip` when set by this
  /// handler, a `User-Agent` match when [DetectCrawler] reports an entry instead
  public static final String CRAWLER_MATCH_HEADER = SensepitchHeaders.PREFIX + "Crawler-Match";

  /// All headers this handler owns, removed from each client request
  private static final List<String> OWNED_HEADERS =
      List.of(
          COUNTRY_HEADER,
          ASN_HEADER,
          CRAWLER_VENDOR_HEADER,
          CRAWLER_LIST_HEADER,
          CRAWLER_TIER_HEADER,
          CRAWLER_TYPES_HEADER,
          CRAWLER_MATCH_HEADER);

  /// Separator of [#CRAWLER_TYPES_HEADER], the one of HTTP header lists
  static final String TYPES_SEPARATOR = ", ";

  /// The traits of the exchange, set when the channel becomes active: per connection on the TLS
  /// listener, per request stream on QUIC, where [QuicConnectionHandler] caches them for the
  /// connection
  static final AttributeKey<IpTraits> IP_TRAITS =
      AttributeKey.valueOf(IpTraitsHandler.class, "ipTraits");

  private final IpTraitsLookup ipTraitsLookup;

  /// @param ipTraitsLookup the lookup captured when this connection's pipeline is created
  public IpTraitsHandler(IpTraitsLookup ipTraitsLookup) {
    this.ipTraitsLookup = ipTraitsLookup;
  }

  /// The traits of the client address of `channel`, looked up by this handler. Trustworthy, unlike
  /// a request header, which a client could have sent itself.
  ///
  /// @return [IpTraits#EMPTY] if the connection has no IP address
  static IpTraits ipTraits(Channel channel) {
    IpTraits traits = channel.attr(IP_TRAITS).get();
    return traits != null ? traits : IpTraits.EMPTY;
  }

  @Override
  public void channelActive(ChannelHandlerContext ctx) throws Exception {
    Channel channel = ctx.channel();
    QuicConnectionHandler quic = ClientConnection.quic(channel);
    if (quic != null) {
      channel.attr(IP_TRAITS).set(quic.ipTraits(ipTraitsLookup));
    } else if (ClientConnection.remoteAddress(channel) instanceof InetSocketAddress remote) {
      channel.attr(IP_TRAITS).set(ipTraitsLookup.lookup(remote.getAddress()));
    }
    super.channelActive(ctx);
  }

  @Override
  public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
    if (msg instanceof HttpRequest request) {
      HttpHeaders headers = request.headers();
      OWNED_HEADERS.forEach(headers::remove);
      setHeaders(headers, ipTraits(ctx.channel()));
    }
    super.channelRead(ctx, msg);
  }

  /// Sets the header of each known trait, a helper of [#channelRead]
  private static void setHeaders(HttpHeaders headers, IpTraits traits) {
    if (traits.isoCountry() != null) {
      headers.set(COUNTRY_HEADER, traits.isoCountry());
    }
    if (traits.isAsnKnown()) {
      headers.set(ASN_HEADER, traits.asn());
    }
    if (traits.crawler() != null) {
      setCrawlerHeaders(headers, traits.crawler(), CrawlerMatch.IP);
    }
  }

  /// Sets the headers of the known crawler of a request, replacing those of another one: the
  /// crawler of the address, or the `User-Agent` entry that decides instead, see [DetectCrawler].
  /// The headers describe one crawler, so the upstream, the request log and
  /// [DeflectorHandler]'s count read the same.
  static void setCrawlerHeaders(HttpHeaders headers, KnownCrawler crawler, CrawlerMatch match) {
    headers.set(CRAWLER_VENDOR_HEADER, crawler.vendor());
    headers.set(CRAWLER_LIST_HEADER, crawler.listName());
    headers.set(CRAWLER_TIER_HEADER, crawler.tier());
    if (crawler.types().isEmpty()) {
      headers.remove(CRAWLER_TYPES_HEADER);
    } else {
      headers.set(CRAWLER_TYPES_HEADER, String.join(TYPES_SEPARATOR, crawler.types()));
    }
    headers.set(CRAWLER_MATCH_HEADER, match.label);
  }
}
