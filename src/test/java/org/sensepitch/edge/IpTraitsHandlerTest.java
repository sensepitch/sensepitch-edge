package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;

import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpVersion;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/// The traits of the client address are looked up once per connection and sent upstream with every
/// request.
///
/// @author Jens Wilke
public class IpTraitsHandlerTest {

  static final InetSocketAddress CLIENT = new InetSocketAddress("192.0.2.7", 4711);

  List<InetAddress> lookedUp = new ArrayList<>();

  EmbeddedChannel channel(SocketAddress remote, IpTraitsCollector lookup) {
    IpTraitsCollector recording =
        (builder, address) -> {
          lookedUp.add(address);
          lookup.collect(builder, address);
        };
    return channel(remote, IpTraitsLookup.fromCollector(recording));
  }

  EmbeddedChannel channel(SocketAddress remote, IpTraitsLookup lookup) {
    return new EmbeddedChannel(new IpTraitsHandler(lookup)) {
      @Override
      protected SocketAddress remoteAddress0() {
        return remote;
      }
    };
  }

  HttpRequest read(EmbeddedChannel channel, HttpRequest request) {
    channel.writeInbound(request);
    return channel.readInbound();
  }

  static HttpRequest request() {
    return new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/");
  }

  /// A list with two types, joined in one header
  static final KnownCrawler BOT =
      new KnownCrawler("test", "bot", 1, List.of("search-engine-crawler", "ai-crawler"));

  @Test
  public void allTraits() {
    EmbeddedChannel channel =
        channel(CLIENT, (builder, address) -> builder.asn(15169).isoCountry("US").crawler(BOT));
    HttpRequest request = read(channel, request());
    HttpHeaders headers = request.headers();
    assertThat(headers.get(IpTraitsHandler.COUNTRY_HEADER)).isEqualTo("US");
    assertThat(headers.get(IpTraitsHandler.ASN_HEADER)).isEqualTo("15169");
    assertThat(headers.get(IpTraitsHandler.CRAWLER_VENDOR_HEADER)).isEqualTo("test");
    assertThat(headers.get(IpTraitsHandler.CRAWLER_LIST_HEADER)).isEqualTo("bot");
    assertThat(headers.get(IpTraitsHandler.CRAWLER_TIER_HEADER)).isEqualTo("1");
    assertThat(headers.get(IpTraitsHandler.CRAWLER_TYPES_HEADER))
        .isEqualTo("search-engine-crawler, ai-crawler");
    assertThat(IpTraitsHandler.ipTraits(channel).crawler()).isEqualTo(BOT);
    assertThat(lookedUp).containsExactly(CLIENT.getAddress());
  }

  /// A list without types sends no types header
  @Test
  public void crawlerWithoutTypes() {
    var crawler = new KnownCrawler("test", "bot", 2, List.of());
    HttpRequest request =
        read(channel(CLIENT, (builder, address) -> builder.crawler(crawler)), request());
    assertThat(request.headers().get(IpTraitsHandler.CRAWLER_TIER_HEADER)).isEqualTo("2");
    assertThat(request.headers().contains(IpTraitsHandler.CRAWLER_TYPES_HEADER)).isFalse();
  }

  /// Nothing known about the address, no header is sent.
  @Test
  public void nothingKnown() {
    EmbeddedChannel channel = channel(CLIENT, (builder, address) -> {});
    HttpRequest request = read(channel, request());
    assertThat(ownedHeaders(request)).isEmpty();
  }

  /// Looked up once per connection, not per request.
  @Test
  public void lookupOncePerConnection() {
    var databaseAddresses = new ArrayList<InetAddress>();
    var crawlerAddresses = new ArrayList<InetAddress>();
    var lookup =
        new CombinedIpTraitsLookup(
            List.of(
                (builder, address) -> {
                  databaseAddresses.add(address);
                  builder.isoCountry("DE");
                }),
            new ProxyMetrics(),
            address -> {
              crawlerAddresses.add(address);
              return BOT;
            });
    for (int connections = 1; connections <= 2; connections++) {
      EmbeddedChannel channel = channel(CLIENT, lookup);
      for (int requests = 0; requests < 2; requests++) {
        HttpRequest forwarded = read(channel, forged());
        assertThat(ownedHeaders(forwarded))
            .containsExactly("DE", "test", "bot", "1", "search-engine-crawler, ai-crawler");
        assertThat(databaseAddresses).hasSize(connections).containsOnly(CLIENT.getAddress());
        assertThat(crawlerAddresses).hasSize(connections).containsOnly(CLIENT.getAddress());
      }
      channel.finishAndReleaseAll();
    }
  }

  /// Without an IP address nothing is looked up, the connection has no traits
  @Test
  public void noInetAddressNoLookup() {
    EmbeddedChannel channel =
        new EmbeddedChannel(
            new IpTraitsHandler(IpTraitsLookup.fromCollector((b, a) -> lookedUp.add(a))));
    HttpRequest request = read(channel, request());
    assertThat(ownedHeaders(request)).isEmpty();
    assertThat(IpTraitsHandler.ipTraits(channel)).isSameAs(IpTraits.EMPTY);
    assertThat(lookedUp).isEmpty();
  }

  /// Headers sent by the client are replaced or removed, so a client cannot pass as a crawler.
  @Test
  public void clientSuppliedHeadersAreNotForwarded() {
    var other = new KnownCrawler("other", "list", 3, List.of("cdn"));
    for (IpTraitsCollector lookup :
        new IpTraitsCollector[] {
          (b, a) -> {}, (b, a) -> b.asn(64496).isoCountry("DE").crawler(other)
        }) {
      HttpRequest request = read(channel(CLIENT, lookup), forged());
      assertThat(ownedHeaders(request))
          .doesNotContain("US", "15169", "google", "googlebot", "1", "search-engine-crawler")
          .doesNotHaveDuplicates();
    }
    EmbeddedChannel noAddress =
        new EmbeddedChannel(new IpTraitsHandler(IpTraitsLookup.fromCollector((b, a) -> {})));
    assertThat(ownedHeaders(read(noAddress, forged()))).isEmpty();
  }

  /// A request with every header of [IpTraitsHandler] set by the client
  static HttpRequest forged() {
    HttpRequest forged = request();
    forged.headers().set(IpTraitsHandler.COUNTRY_HEADER, "US");
    forged.headers().set(IpTraitsHandler.ASN_HEADER, "15169");
    forged.headers().set(IpTraitsHandler.CRAWLER_VENDOR_HEADER, "google");
    forged.headers().set(IpTraitsHandler.CRAWLER_LIST_HEADER, "googlebot");
    forged.headers().set(IpTraitsHandler.CRAWLER_TIER_HEADER, "1");
    forged.headers().set(IpTraitsHandler.CRAWLER_TYPES_HEADER, "search-engine-crawler");
    return forged;
  }

  /// The values of all headers [IpTraitsHandler] owns
  static List<String> ownedHeaders(HttpRequest request) {
    return Stream.of(
            IpTraitsHandler.COUNTRY_HEADER,
            IpTraitsHandler.ASN_HEADER,
            IpTraitsHandler.CRAWLER_VENDOR_HEADER,
            IpTraitsHandler.CRAWLER_LIST_HEADER,
            IpTraitsHandler.CRAWLER_TIER_HEADER,
            IpTraitsHandler.CRAWLER_TYPES_HEADER)
        .flatMap(name -> request.headers().getAll(name).stream())
        .toList();
  }
}
