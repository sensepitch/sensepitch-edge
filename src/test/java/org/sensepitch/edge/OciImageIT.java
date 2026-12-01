package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/// Exercises the OCI image through Docker: the container starts, serves HTTPS, and stops on
/// `SIGTERM`, see `src/test/resources/oci-smoke.sh`.
///
/// Tagged `excessive`, so it runs only nightly and with `-Dexcessive`, whose profile builds the
/// image (system property `ociImage`) from the JAR of the same build before the integration tests:
/// the gate needs no Docker. It adds no coverage, the edge runs in the container without the
/// JaCoCo agent.
@Tag("excessive")
class OciImageIT {

  /// Bounds the whole smoke script: the container starts, serves traffic and stops on
  /// `SIGTERM`, three steps that each may take up to [TestingParameters#PROCESS_START_TIMEOUT].
  static final Duration SMOKE_TIMEOUT = TestingParameters.PROCESS_START_TIMEOUT.multipliedBy(3);

  @TempDir Path dir;

  @Test
  void servesTrafficAndShutsDownOnSigterm() throws Exception {
    Path output = dir.resolve("oci-smoke.log");
    Process smoke =
        new ProcessBuilder(
                "bash", "src/test/resources/oci-smoke.sh", System.getProperty("ociImage"))
            .redirectErrorStream(true)
            .redirectOutput(output.toFile())
            .start();
    try {
      assertThat(smoke.waitFor(SMOKE_TIMEOUT.toSeconds(), TimeUnit.SECONDS))
          .as("OCI smoke test timed out; output:%n%s", Files.readString(output))
          .isTrue();
      assertThat(smoke.exitValue())
          .as("OCI smoke test output:%n%s", Files.readString(output))
          .isZero();
    } finally {
      if (smoke.isAlive()) {
        smoke.destroy();
        if (!smoke.waitFor(TestingParameters.EVENT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
          smoke.destroyForcibly();
        }
      }
    }
  }
}
