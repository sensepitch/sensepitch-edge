package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.maxmind.db.ClosedDatabaseException;
import com.maxmind.db.InvalidDatabaseException;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

/// @author Jens Wilke
public class CombinedIpTraitsLookupTest {

  @RegisterExtension LogCapture logs = new LogCapture();

  ProxyMetrics metrics = new ProxyMetrics();

  /// A crawler address of the test lists from [#knownCrawlerIpLookup()]
  static final String CRAWLER_ADDRESS = "192.0.2.1";

  /// The known crawler of [#CRAWLER_ADDRESS]
  static final KnownCrawler BOT =
      new KnownCrawler("test", "bot", 1, List.of("search-engine-crawler"));

  /// [#BOT] for [#CRAWLER_ADDRESS] only
  static KnownCrawlerIpLookup knownCrawlerIpLookup() {
    InetAddress crawler = InetAddress.ofLiteral(CRAWLER_ADDRESS);
    return address -> address.equals(crawler) ? BOT : null;
  }

  /// [KnownCrawlerIpLookup#EMPTY] names no crawler, the databases still set their traits
  @Test
  public void noKnownCrawlers() throws IOException {
    var lookup =
        new CombinedIpTraitsLookup(
            List.of((builder, address) -> builder.isoCountry("DE")),
            metrics,
            KnownCrawlerIpLookup.EMPTY);
    IpTraits traits = lookup(lookup, CRAWLER_ADDRESS);
    assertThat(traits.isoCountry()).isEqualTo("DE");
    assertThat(traits.crawler()).isNull();
  }

  /// Country and ASN from the databases are combined with the known crawler from the lists.
  @Test
  public void databaseResultsAreCombined() throws IOException {
    var lookup =
        new CombinedIpTraitsLookup(
            List.of(
                (builder, address) -> builder.asn(15169),
                (builder, address) -> builder.isoCountry("US")),
            metrics,
            knownCrawlerIpLookup());
    IpTraits traits = lookup(lookup, CRAWLER_ADDRESS);
    assertThat(traits.asn()).isEqualTo(15169);
    assertThat(traits.isoCountry()).isEqualTo("US");
    assertThat(traits.crawler()).isEqualTo(BOT);
  }

  /// A later database overwrites what an earlier one found, the configuration order decides.
  @Test
  public void laterLookupWins() throws IOException {
    var lookup =
        new CombinedIpTraitsLookup(
            List.of(
                (builder, address) -> builder.isoCountry("DE"),
                (builder, address) -> builder.isoCountry("AT")),
            metrics,
            knownCrawlerIpLookup());
    assertThat(lookup(lookup, "1.2.3.4").isoCountry()).isEqualTo("AT");
  }

  /// A broken database must not fail the request: the error is counted and logged at debug, the
  /// other lookups and the crawler lists still apply.
  @Test
  public void failingLookupIsLoggedAndSkipped() throws IOException {
    var lookup =
        new CombinedIpTraitsLookup(
            List.of(
                (builder, address) -> {
                  throw new IOException("database corrupt");
                },
                (builder, address) -> builder.isoCountry("US")),
            metrics,
            knownCrawlerIpLookup());
    IpTraits traits = lookup(lookup, CRAWLER_ADDRESS);
    assertThat(traits.isAsnKnown()).isFalse();
    assertThat(traits.isoCountry()).isEqualTo("US");
    assertThat(traits.crawler()).isEqualTo(BOT);
    assertThat(metrics.ipLookupErrorCounter.collect().getDataPoints().getFirst().getValue())
        .isOne();
    assertThat(logs.errors()).isEmpty();
    assertThat(logs.entries())
        .filteredOn(e -> e.info().level() == System.Logger.Level.DEBUG)
        .singleElement()
        .satisfies(
            e -> {
              assertThat(e.source()).isEqualTo(CombinedIpTraitsLookup.class.getName());
              assertThat(e.error()).hasMessage("database corrupt");
            });
  }

  /// A collector without resources has nothing to close, its default close does nothing
  @Test
  public void closeWithoutDatabasesDoesNothing() throws Exception {
    var lookup =
        new CombinedIpTraitsLookup(
            List.of((builder, address) -> builder.isoCountry("DE")),
            metrics,
            knownCrawlerIpLookup());
    lookup.close();
    assertThat(lookup(lookup, "1.2.3.4").isoCountry()).isEqualTo("DE");
  }

  /// A failing reader does not keep the others open: all are closed, the first failure is thrown
  /// with the later ones suppressed
  @Test
  public void closeClosesAllReadersAndThrowsFirstFailure() throws Exception {
    List<String> closed = new ArrayList<>();
    var firstFailure = new IOException("a failed");
    var lookup =
        new CombinedIpTraitsLookup(
            List.of(
                new ClosingCollector("a", closed, firstFailure),
                new ClosingCollector("b", closed, firstFailure),
                new ClosingCollector("c", closed, new IOException("c failed"))),
            metrics,
            knownCrawlerIpLookup());
    assertThatThrownBy(lookup::close)
        .isSameAs(firstFailure)
        .satisfies(
            e ->
                assertThat(e.getSuppressed())
                    .singleElement()
                    .extracting(Throwable::getMessage)
                    .isEqualTo("c failed"));
    assertThat(closed).containsExactly("a", "b", "c");
  }

  /// A collector that finds nothing and records its close and throws the supplied failure
  record ClosingCollector(String name, List<String> closed, IOException failure)
      implements IpTraitsCollector {

    @Override
    public void collect(IpTraits.Builder builder, InetAddress address) {}

    @Override
    public void close() throws IOException {
      closed.add(name);
      throw failure;
    }
  }

  private static IpTraits lookup(CombinedIpTraitsLookup lookup, String address) throws IOException {
    return lookup.lookup(InetAddress.getByName(address));
  }

  /// The MaxMind test databases, see `src/test/resources/maxmind/README.md`
  static Path maxmindDatabase(String name) throws Exception {
    return Path.of(CombinedIpTraitsLookupTest.class.getResource("/maxmind/" + name).toURI());
  }

  /// The configured GeoIP2 databases are read and recorded, so the configuration file watcher
  /// reloads when one is replaced. An address the databases do not know, or a network without a
  /// country, leaves the trait unset. The close releases both readers, a lookup afterwards counts
  /// an error per database.
  @Test
  public void geoIp2Databases() throws Exception {
    Path country = maxmindDatabase("GeoIP2-Country-Test.mmdb");
    Path asn = maxmindDatabase("GeoLite2-ASN-Test.mmdb");
    ConfigFiles files = new ConfigFiles();
    var lookup =
        CombinedIpTraitsLookup.create(
            IpLookupConfig.builder()
                .geoIp2(
                    GeoIp2Config.builder()
                        .countryDbPath(country.toString())
                        .asnDbPath(asn.toString())
                        .build())
                .build(),
            metrics,
            files,
            knownCrawlerIpLookup());
    assertThat(files.snapshot().files()).containsKeys(country, asn);
    assertThat(lookup(lookup, "81.2.69.142").isoCountry()).isEqualTo("GB");
    assertThat(lookup(lookup, "1.128.0.1").asn()).isEqualTo(1221);
    IpTraits unknown = lookup(lookup, "10.0.0.1");
    assertThat(unknown.isoCountry()).isNull();
    assertThat(unknown.isAsnKnown()).isFalse();
    // only registered_country and traits in the database
    assertThat(lookup(lookup, "214.1.1.1").isoCountry()).isNull();
    assertThat(logs.messages()).noneMatch(m -> m.contains("lookup failed"));
    lookup.close();
    IpTraits closed = lookup(lookup, "81.2.69.142");
    assertThat(closed.isoCountry()).isNull();
    assertThat(closed.isAsnKnown()).isFalse();
    assertThat(metrics.ipLookupErrorCounter.collect().getDataPoints().getFirst().getValue())
        .isEqualTo(2);
  }

  @Test
  public void corruptCountryDatabaseClosesOpenedReaders(@TempDir Path directory) throws Exception {
    Path asn = maxmindDatabase("GeoLite2-ASN-Test.mmdb");
    Path country = Files.writeString(directory.resolve("country.mmdb"), "invalid database");
    var config =
        IpLookupConfig.builder()
            .geoIp2(
                GeoIp2Config.builder()
                    .asnDbPath(asn.toString())
                    .countryDbPath(country.toString())
                    .build())
            .build();
    List<IpTraitsCollector> opened = new ArrayList<>();
    List<String> closed = new ArrayList<>();
    opened.add(new ClosingCollector("first", closed, new IOException("first failed")));
    opened.add(new ClosingCollector("second", closed, new IOException("second failed")));

    Throwable failure =
        catchThrowable(
            () ->
                CombinedIpTraitsLookup.create(
                    config, metrics, new ConfigFiles(), knownCrawlerIpLookup(), opened));
    assertThat(failure)
        .isInstanceOf(IOException.class)
        .hasMessageStartingWith("Cannot read IP database " + country + ": ")
        .hasCauseInstanceOf(InvalidDatabaseException.class);
    assertThat(opened).hasSize(3);
    try (var reader = opened.getLast()) {
      InetAddress address = InetAddress.getByName("1.128.0.1");
      assertThatThrownBy(() -> reader.collect(IpTraits.builder(), address))
          .isInstanceOf(ClosedDatabaseException.class);
    }
    assertThat(failure.getSuppressed())
        .extracting(Throwable::getMessage)
        .containsExactly("first failed", "second failed");
    assertThat(closed).containsExactly("first", "second");
  }

  /// A truncated IPinfo database is refused with its path: maxmind-db's own message, `newLimit >
  /// capacity`, does not name the file. A file that is no database is named the same way.
  @Test
  public void unreadableIpInfoDatabaseIsNamed(@TempDir Path directory) throws Exception {
    Path database = directory.resolve("ipinfo.mmdb");
    TinyMmdb.writeCountry(database, "DE");
    byte[] valid = Files.readAllBytes(database);
    Files.write(database, Arrays.copyOf(valid, valid.length / 2));
    ConfigFiles files = new ConfigFiles();
    var config =
        IpLookupConfig.builder()
            .ipInfo(IpInfoConfig.builder().path(database.toString()).build())
            .build();
    assertThatThrownBy(
            () -> CombinedIpTraitsLookup.create(config, metrics, files, knownCrawlerIpLookup()))
        .isInstanceOf(IOException.class)
        .hasMessage("Cannot read IP database " + database + ": newLimit > capacity: (125 > 116)")
        .hasCauseInstanceOf(IllegalArgumentException.class);
    assertThat(files.snapshot().files())
        .as("recorded, so the watcher retries when the file is replaced")
        .containsKey(database);
    Files.writeString(database, "not a database");
    assertThatThrownBy(
            () ->
                CombinedIpTraitsLookup.create(
                    config, metrics, new ConfigFiles(), knownCrawlerIpLookup()))
        .isInstanceOf(IOException.class)
        .hasMessageStartingWith("Cannot read IP database " + database + ": ")
        .hasCauseInstanceOf(InvalidDatabaseException.class);
  }

  /// A truncated GeoIP2 ASN database is named as well
  @Test
  public void truncatedAsnDatabaseIsNamed(@TempDir Path directory) throws Exception {
    byte[] valid = Files.readAllBytes(maxmindDatabase("GeoLite2-ASN-Test.mmdb"));
    Path asn = Files.write(directory.resolve("asn.mmdb"), Arrays.copyOf(valid, valid.length / 2));
    var config =
        IpLookupConfig.builder()
            .geoIp2(GeoIp2Config.builder().asnDbPath(asn.toString()).build())
            .build();
    assertThatThrownBy(
            () ->
                CombinedIpTraitsLookup.create(
                    config, metrics, new ConfigFiles(), knownCrawlerIpLookup()))
        .isInstanceOf(IOException.class)
        .hasMessageStartingWith("Cannot read IP database " + asn + ": ");
  }

  /// An ASN-only GeoIP2 configuration opens only the ASN database, the country database is not
  /// opened because it is not configured.
  @Test
  public void asnOnlyGeoIp2Database() throws Exception {
    Path asn = maxmindDatabase("GeoLite2-ASN-Test.mmdb");
    ConfigFiles files = new ConfigFiles();
    var lookup =
        CombinedIpTraitsLookup.create(
            IpLookupConfig.builder()
                .geoIp2(GeoIp2Config.builder().asnDbPath(asn.toString()).build())
                .build(),
            metrics,
            files,
            knownCrawlerIpLookup());
    assertThat(files.snapshot().files()).containsKey(asn);
    assertThat(lookup(lookup, "1.128.0.1").asn()).isEqualTo(1221);
  }
}
