package org.sensepitch.edge;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/// Combines the IP databases and the crawler IP lists, see [KnownCrawlerIpLookup]. A database that
/// throws on a lookup is a request level event: it is counted in
/// [ProxyMetrics#ipLookupErrorCounter] and logged at debug, the first one at warning, see
/// [ProxyLogger] for the levels, and the other databases are still queried. The database readers
/// it opened are released with [#close()]; a reload replaces the lookup and closes the old one a
/// few seconds later, see [EdgeState#closeReplacedBy].
///
/// @author Jens Wilke
public class CombinedIpTraitsLookup implements IpTraitsLookup, AutoCloseable {

  private static final ProxyLogger LOG = ProxyLogger.get(CombinedIpTraitsLookup.class);

  private final List<IpTraitsCollector> collectors;
  private final KnownCrawlerIpLookup knownCrawlerIpLookup;
  private final ProxyMetrics metrics;

  /// Opens the configured databases. If construction fails, closes the readers opened so far and
  /// suppresses cleanup failures on the original.
  ///
  /// @param files records the database files, which the database readers open themselves
  /// @param knownCrawlerIpLookup the parsed crawler IP lists, see [EdgeState#build]
  public static CombinedIpTraitsLookup create(
      IpLookupConfig cfg,
      ProxyMetrics metrics,
      ConfigFiles files,
      KnownCrawlerIpLookup knownCrawlerIpLookup)
      throws IOException {
    return create(cfg, metrics, files, knownCrawlerIpLookup, new ArrayList<>());
  }

  /// Accumulates the readers owned by this attempt until the completed lookup takes ownership.
  static CombinedIpTraitsLookup create(
      IpLookupConfig cfg,
      ProxyMetrics metrics,
      ConfigFiles files,
      KnownCrawlerIpLookup knownCrawlerIpLookup,
      List<IpTraitsCollector> collectors)
      throws IOException {
    try {
      if (cfg.geoIp2() != null) {
        if (cfg.geoIp2().asnDbPath() != null) {
          collectors.add(open(files, cfg.geoIp2().asnDbPath(), GeoIp2AsnLookup::new));
        }
        if (cfg.geoIp2().countryDbPath() != null) {
          collectors.add(open(files, cfg.geoIp2().countryDbPath(), GeoIp2CountryLookup::new));
        }
      }
      // a built configuration has the path, configured or derived from the token
      if (cfg.ipInfo() != null) {
        collectors.add(open(files, cfg.ipInfo().path(), IpInfoCountryAndAsnLookup::new));
      }
      return new CombinedIpTraitsLookup(collectors, metrics, knownCrawlerIpLookup);
    } catch (Throwable failure) {
      closeAfterFailure(collectors.iterator(), failure);
      throw failure;
    }
  }

  /// Records `path` for the configuration file watcher, then opens the database. A missing file
  /// fails in [ConfigFiles#record] with its path. A file the reader refuses fails with its path
  /// too, which the reader's own message may lack: maxmind-db 3.2.0 reports a truncated file only
  /// as `newLimit > capacity`. The path names the file a downloader left broken.
  private static IpTraitsCollector open(ConfigFiles files, String path, DatabaseOpener opener)
      throws IOException {
    files.record(Path.of(path));
    try {
      return opener.open(path);
    } catch (IOException | RuntimeException e) {
      throw new IOException("Cannot read IP database " + path + ": " + e.getMessage(), e);
    }
  }

  /// The constructor of a database reader
  @FunctionalInterface
  private interface DatabaseOpener {
    IpTraitsCollector open(String path) throws IOException;
  }

  /// @param collectors queried in order for each address, a later one overwrites what an earlier
  ///   one found, and closed by [#close()]. Tests pass fakes here instead of databases.
  /// @param knownCrawlerIpLookup the crawler IP lists, tests pass their own
  CombinedIpTraitsLookup(
      List<IpTraitsCollector> collectors,
      ProxyMetrics metrics,
      KnownCrawlerIpLookup knownCrawlerIpLookup) {
    this.collectors = List.copyOf(collectors);
    this.metrics = metrics;
    this.knownCrawlerIpLookup = knownCrawlerIpLookup;
  }

  /// The crawler IP lists, [KnownCrawlerIpLookup#EMPTY] without `ipLookup.knownCrawlers`, see
  /// [EdgeState#build]. They are immutable and not released by [#close()].
  KnownCrawlerIpLookup knownCrawlerIpLookup() {
    return knownCrawlerIpLookup;
  }

  @Override
  public IpTraits lookup(InetAddress address) {
    var builder = IpTraits.builder();
    for (IpTraitsCollector db : collectors) {
      try {
        db.collect(builder, address);
      } catch (Exception e) {
        lookupException(e);
      }
    }
    builder.crawler(knownCrawlerIpLookup.lookup(address));
    return builder.build();
  }

  /// Counts a failed database lookup, a request level event, see the class doc
  private void lookupException(Exception e) {
    LOG.incrementAndWarnOnce(
        metrics.ipLookupErrorCounter, ProxyLogger.NO_LABELS, null, "IP database lookup failed", e);
  }

  /// Closes the database readers this lookup owns, so a reload that replaces the lookup releases
  /// them. Called delayed by [EdgeState#closeReplacedBy]. A lookup after the close finds its
  /// reader closed, which [#lookup(InetAddress)] counts as an IP lookup error. Every reader is
  /// closed even if one fails; the first failure is thrown, later ones are suppressed in it.
  @Override
  public void close() throws Exception {
    var remaining = collectors.iterator();
    try {
      while (remaining.hasNext()) {
        remaining.next().close();
      }
    } catch (Throwable failure) {
      closeAfterFailure(remaining, failure);
      throw failure;
    }
  }

  /// Releases every remaining reader while preserving the failure that triggered cleanup.
  private static void closeAfterFailure(Iterator<IpTraitsCollector> remaining, Throwable failure) {
    while (remaining.hasNext()) {
      try {
        remaining.next().close();
      } catch (Throwable cleanup) {
        if (cleanup != failure) {
          failure.addSuppressed(cleanup);
        }
      }
    }
  }
}
