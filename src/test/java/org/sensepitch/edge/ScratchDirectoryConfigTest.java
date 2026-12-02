package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/// The configuration of the downloads: the paths [ProxyConfig.Builder] derives from
/// [ProcessConfig#scratchDirectory()], the rejected combinations, and the sources
/// [ScratchDownloads#sources(ProxyConfig, ConfigFiles)] takes from a built record. The YAML round
/// trip is in `ConfigRoundTripBDDTest`, the downloads in `ScratchDownloadsTest`.
///
/// @author Jens Wilke
class ScratchDirectoryConfigTest {

  static final String SCRATCH = "/var/lib/sensepitch";

  static final SecretConfig TOKEN = SecretConfig.builder().value("token").build();

  static final ScratchDownloads DOWNLOADS =
      new ScratchDownloads(
          null, RandomNumberProvider.THREAD_LOCAL, ScratchDownloads.DOWNLOAD_TIMEOUT);

  /// An environment without a default scratch directory, as in the test JVMs
  static final ProxyEnvironment NO_DEFAULT = new ProxyEnvironment(1);

  @TempDir Path dir;

  static ProcessConfig scratch(String directory) {
    return ProcessConfig.builder().scratchDirectory(directory).build();
  }

  /// Without a scratch directory nothing changes and nothing is downloaded
  @Test
  void withoutScratchDirectoryNothingIsDerived() {
    ProxyConfig config = ProxyConfig.builder().build();
    assertThat(config.ipLookup()).isNull();
    assertThat(DOWNLOADS.sources(config, new ConfigFiles())).isEmpty();
    IpLookupConfig databases =
        IpLookupConfig.builder()
            .ipInfo(IpInfoConfig.builder().path("/data/ipinfo.mmdb").build())
            .build();
    assertThat(ProxyConfig.builder().ipLookup(databases).build().ipLookup()).isEqualTo(databases);
  }

  /// The scratch directory alone downloads the crawler release, `ipLookup` is not needed
  @Test
  void scratchDirectoryDownloadsTheRelease() {
    ProxyConfig config = ProxyConfig.builder().process(scratch(SCRATCH)).build();
    assertThat(config.ipLookup())
        .isEqualTo(
            IpLookupConfig.builder()
                .knownCrawlers(
                    KnownCrawlersConfig.builder().directory(SCRATCH + "/known-crawlers").build())
                .build());
    assertThat(DOWNLOADS.sources(config, new ConfigFiles()))
        .containsExactly(
            new KnownCrawlersDownload(
                Path.of(SCRATCH, "known-crawlers"), KnownCrawlersDownload.RELEASE_URI));
  }

  /// A configured directory is read as it is and not downloaded; the token downloads the
  /// database, read from a file
  @Test
  void configuredDirectoryIsNotDownloaded() throws Exception {
    Path tokenFile = Files.writeString(dir.resolve("token"), "from-file\n");
    KnownCrawlersConfig configured =
        KnownCrawlersConfig.builder().directory("/data/crawlers").build();
    ProxyConfig config =
        ProxyConfig.builder()
            .process(scratch(SCRATCH))
            .ipLookup(
                IpLookupConfig.builder()
                    .knownCrawlers(configured)
                    .ipInfo(
                        IpInfoConfig.builder()
                            .token(SecretConfig.builder().file(tokenFile.toString()).build())
                            .build())
                    .build())
            .build();
    assertThat(config.ipLookup().knownCrawlers()).isEqualTo(configured);
    assertThat(config.ipLookup().ipInfo().path()).isEqualTo(SCRATCH + "/ipinfo_lite.mmdb");
    ConfigFiles files = new ConfigFiles();
    assertThat(DOWNLOADS.sources(config, files))
        .containsExactly(
            new IpInfoDownload(
                Path.of(SCRATCH, "ipinfo_lite.mmdb"), "from-file", IpInfoDownload.API_URI));
    assertThat(files.snapshot().files()).containsOnlyKeys(tokenFile.toAbsolutePath());
  }

  /// The default scratch directory of the host comes with the loaders' builder; the crawler
  /// release there may be missing at the start, see [EdgeState], a configured directory may not
  @Test
  void defaultScratchDirectoryOfTheHost() {
    ProxyEnvironment host = new ProxyEnvironment(1, SCRATCH);
    ProxyConfig config = ProxyConfig.builder(host).build();
    assertThat(config.process().scratchDirectory()).isEqualTo(SCRATCH);
    assertThat(config.ipLookup().knownCrawlers().directory())
        .isEqualTo(SCRATCH + "/known-crawlers");
    assertThat(ProxyConfig.builder().build().process().scratchDirectory()).isNull();
    Path crawlers = Path.of(SCRATCH, "known-crawlers");
    assertThat(KnownCrawlersDownload.inDefaultScratchDirectory(crawlers, host)).isTrue();
    assertThat(
            KnownCrawlersDownload.inDefaultScratchDirectory(
                Path.of("/data/scratch/known-crawlers"), host))
        .isFalse();
    assertThat(KnownCrawlersDownload.inDefaultScratchDirectory(crawlers, NO_DEFAULT)).isFalse();
  }

  /// Disabled downloads derive nothing, also with a scratch directory, and refuse a token
  @Test
  void disabledDownloadsDeriveNothing() {
    ProcessConfig disabled =
        ProcessConfig.builder().scratchDirectory(SCRATCH).disableAutomaticDownloads(true).build();
    ProxyConfig config = ProxyConfig.builder().process(disabled).build();
    assertThat(config.ipLookup()).isNull();
    assertThat(DOWNLOADS.sources(config, new ConfigFiles())).isEmpty();
    assertThatThrownBy(
            () ->
                ProxyConfig.builder()
                    .process(disabled)
                    .ipLookup(
                        IpLookupConfig.builder()
                            .ipInfo(IpInfoConfig.builder().token(TOKEN).build())
                            .build())
                    .build())
        .hasMessageStartingWith("ipLookup.ipInfo.token needs process.scratchDirectory");
  }

  @Test
  void tokenWithoutScratchDirectoryIsRejected() {
    assertThatThrownBy(
            () ->
                ProxyConfig.builder()
                    .ipLookup(
                        IpLookupConfig.builder()
                            .ipInfo(IpInfoConfig.builder().token(TOKEN).build())
                            .build())
                    .build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "ipLookup.ipInfo.token needs process.scratchDirectory, the destination of the"
                + " download, and automatic downloads");
  }

  /// The token would download to a file nobody reads
  @Test
  void tokenWithAnotherPathIsRejected() {
    assertThatThrownBy(
            () ->
                ProxyConfig.builder()
                    .process(scratch(SCRATCH))
                    .ipLookup(
                        IpLookupConfig.builder()
                            .ipInfo(
                                IpInfoConfig.builder()
                                    .token(TOKEN)
                                    .path("/data/ipinfo.mmdb")
                                    .build())
                            .build())
                    .build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "ipLookup.ipInfo.token downloads to "
                + SCRATCH
                + "/ipinfo_lite.mmdb, remove ipLookup.ipInfo.path or the token");
  }
}
