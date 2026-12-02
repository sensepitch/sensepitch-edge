package org.sensepitch.edge;

import lombok.Builder;

/// The crawler IP lists of the
/// [Sensepitch Known Crawlers](https://github.com/sensepitch/sensepitch-known-crawlers) release,
/// read from a directory. The IP lookup reports the most relevant list an address matches, the
/// lowest tier, then vendor and list name in alphabetical order, see [IpTraits#crawler()];
/// whether it is admitted as a crawler is configured in [DetectCrawlerConfig]. See
/// [KnownCrawlerIpLookup] for the format.
///
/// @param directory the directory with the release's zip files, e.g.
///   `sensepitch-known-crawlers-tier1.zip`; other files in it are ignored. Required; without
///   `ipLookup.knownCrawlers` and with [ProcessConfig#scratchDirectory()] set, the edge downloads
///   the release into `<scratchDirectory>/known-crawlers`, see [ScratchDownloads]. The start is
///   refused if the directory is missing, holds no list, a broken zip or a zip of an unknown
///   format version; a reload with such a directory is rejected and the active lists stay.
/// @author Jens Wilke
@Builder(toBuilder = true)
public record KnownCrawlersConfig(String directory) {

  /// Completed by Lombok, which generates everything but [#build()]
  public static class Builder {

    /// @throws IllegalArgumentException if `directory` is missing
    public KnownCrawlersConfig build() {
      if (directory == null) {
        throw new IllegalArgumentException(
            "ipLookup.knownCrawlers.directory is missing; to download the release, omit"
                + " ipLookup.knownCrawlers and set process.scratchDirectory");
      }
      return new KnownCrawlersConfig(directory);
    }
  }
}
