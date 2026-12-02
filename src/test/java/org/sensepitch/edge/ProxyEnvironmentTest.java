package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/// The default scratch directory of the host, see [ProxyEnvironment#defaultScratchDirectory()].
/// The unwritable case needs a user that file permissions apply to, not root.
///
/// @author Jens Wilke
class ProxyEnvironmentTest {

  @TempDir Path home;

  /// Below a writable home, created by the first download
  @Test
  void writableHomeGivesTheDirectory() throws Exception {
    String expected = home.resolve(".cache/sensepitch").toString();
    assertThat(ProxyEnvironment.defaultScratchDirectory(home.toString())).isEqualTo(expected);
    Files.createDirectories(home.resolve(".cache/sensepitch"));
    assertThat(ProxyEnvironment.defaultScratchDirectory(home.toString())).isEqualTo(expected);
  }

  /// No home, as in the test JVMs, no default and no download
  @Test
  void noHomeGivesNoDirectory() {
    assertThat(ProxyEnvironment.defaultScratchDirectory(null)).isNull();
    assertThat(ProxyEnvironment.defaultScratchDirectory(" ")).isNull();
    assertThat(ProxyEnvironment.defaultScratchDirectory("relative-home-that-does-not-exist"))
        .isNull();
  }

  /// A directory that cannot be written or created gives no default
  @Test
  void unwritableHomeGivesNoDirectory() throws Exception {
    Path file = Files.writeString(home.resolve("file"), "not a directory");
    assertThat(ProxyEnvironment.defaultScratchDirectory(file.toString())).isNull();
    Path readOnly = Files.createDirectory(home.resolve("read-only"));
    Files.setPosixFilePermissions(readOnly, PosixFilePermissions.fromString("r-xr-xr-x"));
    assertThat(ProxyEnvironment.defaultScratchDirectory(readOnly.toString())).isNull();
  }
}
