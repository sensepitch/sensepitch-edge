package org.sensepitch.edge;

import io.netty.handler.codec.DateFormatter;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Optional;

/// The tier zips of the Sensepitch Known Crawlers release, downloaded from its stable URLs into
/// the directory [ReleasedListsKnownCrawlerIpLookup] reads, see [ScratchDownloads]. The release's
/// `complete` zip is left out, it repeats the tiers. A zip is requested with `If-Modified-Since`,
/// the `Last-Modified` of the copy, which is kept as the modification time of the file, so the
/// validator survives a restart without a state file. A new zip is checked with
/// [ReleasedListsKnownCrawlerIpLookup#check(Path)]; the new zips are renamed into place
/// together, after every tier succeeded, see [#refresh].
///
/// @param directory the destination, `<scratchDirectory>/known-crawlers`
/// @param baseUri the location of the zips, [#RELEASE_URI], or a test server
/// @author Jens Wilke
record KnownCrawlersDownload(Path directory, URI baseUri) implements DownloadSource {

  /// The `source` label of the failure metric
  static final String SOURCE = "known_crawlers";

  /// The directory of the release below the scratch directory
  static final String DIRECTORY = "known-crawlers";

  /// The stable URLs of the latest release, `<RELEASE_URI><FILE_PREFIX><tier>.zip`, see the
  /// release notes of Sensepitch Known Crawlers
  static final URI RELEASE_URI = URI.create("https://data.sensepitch.org/");

  /// The file name of a tier zip is this, the tier and [ReleasedListsKnownCrawlerIpLookup#ZIP_SUFFIX]
  static final String FILE_PREFIX = "sensepitch-known-crawlers-";

  static final List<String> TIERS = List.of("tier1", "tier2", "tier3");

  /// Starts the name of the temporary file, which also does not end with the zip suffix, so the
  /// reader ignores it
  static final String TEMPORARY_PREFIX = ".";

  /// The source of a built configuration: the release is downloaded if
  /// `ipLookup.knownCrawlers.directory` is the one derived from the scratch directory, see
  /// [ProxyConfig.Builder]
  ///
  /// @param lookup the IP lookup of a built configuration with a scratch directory, not `null`
  static Optional<DownloadSource> of(IpLookupConfig lookup, Path scratchDirectory) {
    Path derived = directory(scratchDirectory);
    return Path.of(lookup.knownCrawlers().directory()).equals(derived)
        ? Optional.of(new KnownCrawlersDownload(derived, RELEASE_URI))
        : Optional.empty();
  }

  /// The directory the release is downloaded into, see [ProcessConfig#scratchDirectory()]
  static Path directory(Path scratchDirectory) {
    return scratchDirectory.resolve(DIRECTORY);
  }

  /// Whether `directory` is the release in the default scratch directory of the host, which the
  /// edge starts without, see [EdgeState]. A directory configured to the default path counts as
  /// the default.
  static boolean inDefaultScratchDirectory(Path directory, ProxyEnvironment environment) {
    return environment.defaultScratchDirectory() != null
        && directory.equals(directory(Path.of(environment.defaultScratchDirectory())));
  }

  @Override
  public String name() {
    return SOURCE;
  }

  /// @return `true` if every tier zip exists
  @Override
  public boolean present() {
    return TIERS.stream().allMatch(tier -> Files.isRegularFile(zip(tier)));
  }

  /// Downloads the tiers one after the other into temporary files, stops at the first failure,
  /// and renames the new ones into place only when every tier succeeded: the directory holds a
  /// complete release, never tiers of two releases, and a failed first download leaves no zip.
  /// The renames are separate moves; a reload between them reads the old and the new release for
  /// a moment, each zip complete on its own.
  @Override
  public void refresh(DownloadClient client) throws IOException, InterruptedException {
    Files.createDirectories(directory);
    List<Path> newZips = new ArrayList<>();
    try {
      for (String tier : TIERS) {
        Path zip = zip(tier);
        if (download(client, zip)) {
          newZips.add(zip);
        }
      }
      for (Path zip : newZips) {
        Files.move(
            temporary(zip),
            zip,
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING);
      }
    } finally {
      // a rejected or failed download, the empty body of a 304, or the new tiers of a release
      // that failed in another tier; renamed, it is gone
      for (String tier : TIERS) {
        Files.deleteIfExists(temporary(zip(tier)));
      }
    }
  }

  private Path zip(String tier) {
    return directory.resolve(FILE_PREFIX + tier + ReleasedListsKnownCrawlerIpLookup.ZIP_SUFFIX);
  }

  /// The file a tier zip is downloaded to before it is renamed into place
  private Path temporary(Path zip) {
    return directory.resolve(
        TEMPORARY_PREFIX + zip.getFileName() + ScratchDownloads.TEMPORARY_SUFFIX);
  }

  /// Downloads one tier zip to its [#temporary(Path)] file unless the copy is current, checks it
  /// and sets its `Last-Modified`, a helper of [#refresh]
  ///
  /// @return `true` if a new zip is in the temporary file, `false` if the copy is current
  /// @throws DownloadException if the server refuses it or the zip is rejected
  private boolean download(DownloadClient client, Path zip)
      throws IOException, InterruptedException {
    String fileName = zip.getFileName().toString();
    HttpRequest.Builder request = HttpRequest.newBuilder(baseUri.resolve(fileName));
    if (Files.exists(zip)) {
      Date copy = new Date(Files.getLastModifiedTime(zip).toMillis());
      request.header("If-Modified-Since", DateFormatter.format(copy));
    }
    Path temporary = temporary(zip);
    HttpResponse<Path> response =
        client.send(request.build(), HttpResponse.BodyHandlers.ofFile(temporary));
    int status = response.statusCode();
    if (status == HttpResponseStatus.NOT_MODIFIED.code()) {
      return false;
    }
    if (status != HttpResponseStatus.OK.code()) {
      throw new DownloadException(fileName + ": HTTP status " + status);
    }
    try {
      ReleasedListsKnownCrawlerIpLookup.check(temporary);
    } catch (IOException e) {
      throw new DownloadException(fileName + " rejected: " + e.getMessage(), e);
    }
    Date lastModified =
        DateFormatter.parseHttpDate(response.headers().firstValue("Last-Modified").orElse(""));
    if (lastModified != null) {
      Files.setLastModifiedTime(temporary, FileTime.fromMillis(lastModified.getTime()));
    }
    return true;
  }
}
