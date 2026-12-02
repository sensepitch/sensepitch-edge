package org.sensepitch.edge;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.maxmind.db.Reader;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Optional;

/// The IPinfo Lite database, downloaded with the account's token, see [ScratchDownloads]. IPinfo
/// documents no conditional requests, but a checksum endpoint whose requests do not count toward
/// the download cap: the edge asks it first and downloads only when its `sha256` differs from the
/// copy's, or when the checksum request fails. The download answers with a redirect to a signed
/// URL, which the client follows. A new database is opened once with the MaxMind reader before it
/// is renamed into place. The URLs carry the token, so neither they nor the token are logged.
///
/// @param file the destination, `<scratchDirectory>/ipinfo_lite.mmdb`
/// @param token the IPinfo access token
/// @param baseUri [#API_URI], or a test server
/// @author Jens Wilke
record IpInfoDownload(Path file, String token, URI baseUri) implements DownloadSource {

  private static final ProxyLogger LOG = ProxyLogger.get(IpInfoDownload.class);

  /// The `source` label of the failure metric
  static final String SOURCE = "ipinfo";

  /// The database in the scratch directory
  static final String FILE = "ipinfo_lite.mmdb";

  /// The IPinfo download API, the base of [#DATABASE_PATH] and [#CHECKSUMS_PATH]
  static final URI API_URI = URI.create("https://ipinfo.io/");

  /// The database, relative to the base URI
  static final String DATABASE_PATH = "data/ipinfo_lite.mmdb";

  /// The checksums of the database, inferred from the documented pattern `/data/.../checksums`,
  /// see `doc/design/common-scratchdir-and-automatic-refresh.md`
  static final String CHECKSUMS_PATH = DATABASE_PATH + "/checksums";

  /// Logged when the checksum request fails, followed by the status or exception class
  static final String CHECKSUM_FAILED =
      "IPinfo checksum request failed, downloading the database: ";

  /// The source of a built configuration: the database is downloaded if a token is set, to the
  /// `ipLookup.ipInfo.path` derived from the scratch directory, see [ProxyConfig.Builder]
  ///
  /// @param lookup the IP lookup of a built configuration with a scratch directory, not `null`
  /// @param files reads the token, so a changed token file reloads
  static Optional<DownloadSource> of(IpLookupConfig lookup, ConfigFiles files) {
    IpInfoConfig ipInfo = lookup.ipInfo();
    return ipInfo == null || ipInfo.token() == null
        ? Optional.empty()
        : Optional.of(
            new IpInfoDownload(Path.of(ipInfo.path()), files.secret(ipInfo.token()), API_URI));
  }

  /// The file the database is downloaded to, see [ProcessConfig#scratchDirectory()]
  static Path file(Path scratchDirectory) {
    return scratchDirectory.resolve(FILE);
  }

  @Override
  public String name() {
    return SOURCE;
  }

  @Override
  public boolean present() {
    return Files.isRegularFile(file);
  }

  @Override
  public Path destination() {
    return file;
  }

  @Override
  public Path stateFile() {
    return file.resolveSibling(SOURCE + ScratchDownloads.STATE_SUFFIX);
  }

  @Override
  public boolean refresh(DownloadClient client) throws IOException, InterruptedException {
    if (present() && checksumMatches(client)) {
      return false;
    }
    Path temporary = file.resolveSibling(file.getFileName() + ScratchDownloads.TEMPORARY_SUFFIX);
    // the default scratch directory is created by the first download
    Files.createDirectories(file.toAbsolutePath().getParent());
    try {
      HttpResponse<Path> response =
          client.send(request(DATABASE_PATH), HttpResponse.BodyHandlers.ofFile(temporary));
      if (response.statusCode() != HttpResponseStatus.OK.code()) {
        throw new DownloadException("HTTP status " + response.statusCode());
      }
      try (Reader reader = new Reader(temporary.toFile())) {
        // opening reads the metadata, which a truncated or foreign file lacks
      } catch (IOException | RuntimeException e) {
        throw new DownloadException("database rejected: " + e.getMessage(), e);
      }
      Files.move(
          temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      return true;
    } finally {
      // a rejected or failed download; renamed, it is gone
      Files.deleteIfExists(temporary);
    }
  }

  /// Asks the checksum endpoint, for [#refresh]
  ///
  /// @return `true` if the `sha256` of the copy is the published one; `false` if it differs or
  ///   the request fails, which is logged, then the database is downloaded
  private boolean checksumMatches(DownloadClient client) throws InterruptedException {
    try {
      HttpResponse<byte[]> response =
          client.send(request(CHECKSUMS_PATH), HttpResponse.BodyHandlers.ofByteArray());
      if (response.statusCode() != HttpResponseStatus.OK.code()) {
        throw new DownloadException("HTTP status " + response.statusCode());
      }
      String published =
          new ObjectMapper().readTree(response.body()).path("checksums").path("sha256").asText();
      return MessageDigest.isEqual(HexFormat.of().parseHex(published), sha256(file));
    } catch (IOException | RuntimeException e) {
      LOG.warn(CHECKSUM_FAILED + ScratchDownloads.describe(e));
      return false;
    }
  }

  /// The request for a path below the base URI, with the token
  private HttpRequest request(String path) {
    String query = "?token=" + URLEncoder.encode(token, StandardCharsets.UTF_8);
    return HttpRequest.newBuilder(baseUri.resolve(path + query)).build();
  }

  /// SHA-256 of a file, read in chunks: the database has tens of megabytes
  private static byte[] sha256(Path file) throws IOException {
    MessageDigest digest = Digests.newSha256();
    try (InputStream in = new DigestInputStream(Files.newInputStream(file), digest)) {
      in.transferTo(OutputStream.nullOutputStream());
    }
    return digest.digest();
  }

  /// Without the token, so a logged source does not reveal it
  @Override
  public String toString() {
    return "IpInfoDownload[file=" + file + ", baseUri=" + baseUri + "]";
  }
}
