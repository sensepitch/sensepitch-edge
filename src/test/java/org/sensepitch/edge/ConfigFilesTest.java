package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/// Reading and recording the files a configuration references, see [ConfigFiles]
///
/// @author Jens Wilke
class ConfigFilesTest {

  @TempDir Path dir;

  final ConfigFiles files = new ConfigFiles();

  /// Replaces the file by a rename, like editors and Kubernetes do
  void replace(Path file, String content) throws IOException {
    Path tmp = dir.resolve("tmp");
    Files.writeString(tmp, content);
    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }

  @Test
  void readFileIsRecordedWithItsFingerprint() throws IOException {
    Path file = Files.writeString(dir.resolve("x.pem"), "x");
    assertThat(files.read(file)).containsExactly('x');
    ConfigFiles.Snapshot snapshot = files.snapshot();
    assertThat(snapshot.files()).containsOnlyKeys(file.toAbsolutePath());
    assertThat(snapshot.unchanged()).isTrue();
  }

  @Test
  void openFileIsRecorded() throws IOException {
    Path file = Files.writeString(dir.resolve("x.pem"), "x");
    try (InputStream in = files.open(file.toString())) {
      assertThat(in.read()).isEqualTo('x');
    }
    assertThat(files.snapshot().files()).containsOnlyKeys(file.toAbsolutePath());
  }

  @Test
  void classpathResourceIsNotRecorded() throws IOException {
    try (InputStream in = files.open("classpath:ssl/test.crt")) {
      assertThat(in.read()).isNotNegative();
    }
    try (InputStream in = files.open("classpath:/ssl/test.crt")) {
      assertThat(in.read()).isNotNegative();
    }
    assertThat(files.snapshot().files()).isEmpty();
  }

  /// A missing file is recorded as absent, so the watcher retries a rejected configuration when
  /// the file appears; a class path resource is not recorded
  @Test
  void missingLocationIsRejectedAndRecordedAsAbsent() throws IOException {
    assertThatThrownBy(() -> files.open("classpath:ssl/missing.crt"))
        .isInstanceOf(FileNotFoundException.class)
        .hasMessageContaining("ssl/missing.crt");
    Path crt = dir.resolve("missing.crt");
    Path mmdb = dir.resolve("missing.mmdb");
    assertThatThrownBy(() -> files.open(crt.toString())).isInstanceOf(NoSuchFileException.class);
    assertThatThrownBy(() -> files.record(mmdb)).isInstanceOf(NoSuchFileException.class);
    ConfigFiles.Snapshot snapshot = files.snapshot();
    assertThat(snapshot.files())
        .containsOnly(
            Map.entry(crt.toAbsolutePath(), ConfigFiles.Fingerprint.ABSENT),
            Map.entry(mmdb.toAbsolutePath(), ConfigFiles.Fingerprint.ABSENT));
    assertThat(snapshot.unchanged()).isTrue();
    Files.writeString(crt, "x");
    assertThat(snapshot.unchanged()).isFalse();
  }

  /// If a file changes between two reads of one build, the first fingerprint is kept, so the
  /// watcher sees the change
  @Test
  void firstFingerprintIsKept() throws IOException {
    Path file = Files.writeString(dir.resolve("x.pem"), "x");
    files.record(file);
    replace(file, "changed");
    files.read(file);
    assertThat(files.snapshot().unchanged()).isFalse();
  }

  @Test
  void rewriteChangesTheFingerprint() throws IOException {
    Path file = Files.writeString(dir.resolve("x.pem"), "x");
    files.record(file);
    Files.writeString(file, "longer");
    assertThat(files.snapshot().unchanged()).isFalse();
  }

  @Test
  void deletedFileIsChanged() throws IOException {
    Path file = Files.writeString(dir.resolve("x.pem"), "x");
    files.record(file);
    Files.delete(file);
    assertThat(files.snapshot().unchanged()).isFalse();
  }

  /// A Kubernetes ConfigMap or Secret volume swaps the `..data` link to a new directory, the file
  /// path stays the same
  @Test
  void symlinkSwapChangesTheFingerprint() throws IOException {
    Path first = Files.createDirectory(dir.resolve("..data_v1"));
    Files.writeString(first.resolve("token"), "same");
    Path data = Files.createSymbolicLink(dir.resolve("..data"), Path.of("..data_v1"));
    Path token = Files.createSymbolicLink(dir.resolve("token"), Path.of("..data/token"));
    files.read(token);
    Path second = Files.createDirectory(dir.resolve("..data_v2"));
    Files.writeString(second.resolve("token"), "same");
    Path newLink = Files.createSymbolicLink(dir.resolve("..data.new"), Path.of("..data_v2"));
    Files.move(newLink, data, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    assertThat(files.snapshot().unchanged()).isFalse();
  }

  /// A file read through a component is recorded in the component and in the build at the same
  /// time, also a missing file whose read fails; the build's other files stay out of the
  /// component
  @Test
  void componentRecordsInTheBuild() throws IOException {
    Path own = Files.writeString(dir.resolve("own.pem"), "own");
    files.read(own);
    ConfigFiles component = files.component();
    Path read = Files.writeString(dir.resolve("x.pem"), "x");
    Path missing = dir.resolve("missing.pem");
    component.read(read);
    assertThatThrownBy(() -> component.read(missing)).isInstanceOf(NoSuchFileException.class);
    assertThat(component.snapshot().files())
        .containsOnlyKeys(read.toAbsolutePath(), missing.toAbsolutePath());
    assertThat(files.snapshot().files())
        .containsOnlyKeys(own.toAbsolutePath(), read.toAbsolutePath(), missing.toAbsolutePath())
        .containsEntry(missing.toAbsolutePath(), ConfigFiles.Fingerprint.ABSENT);
  }

  /// A listing returns the regular files with the suffix in name order and records the
  /// directory's listing, not the files: other files, e.g. a download under a temporary name, and
  /// a directory with the suffix leave its fingerprint unchanged
  @Test
  void listingRecordsTheMatchingFiles() throws IOException {
    Path b = Files.writeString(dir.resolve("b.zip"), "b");
    Path a = Files.writeString(dir.resolve("a.zip"), "a");
    Files.createDirectory(dir.resolve("old.zip"));
    assertThat(files.list(dir, ".zip")).containsExactly(a.toAbsolutePath(), b.toAbsolutePath());
    Path listing = dir.toAbsolutePath().resolve("*.zip");
    assertThat(files.snapshot().files()).containsOnlyKeys(listing);
    assertThat(files.snapshot().files().get(listing).size()).isEqualTo(2);
    Files.writeString(dir.resolve("c.zip.tmp"), "partial");
    assertThat(files.snapshot().unchanged()).isTrue();
  }

  /// A matching file added, replaced by a rename or removed changes the listing
  @ParameterizedTest
  @ValueSource(strings = {"added", "replaced", "removed"})
  void changedMatchingFileChangesTheListing(String change) throws IOException {
    Path zip = Files.writeString(dir.resolve("a.zip"), "a");
    files.list(dir, ".zip");
    switch (change) {
      case "added" -> Files.writeString(dir.resolve("b.zip"), "b");
      case "replaced" -> replace(zip, "a");
      default -> Files.delete(zip);
    }
    assertThat(files.snapshot().unchanged()).isFalse();
  }

  /// An empty directory is a listing without files, a file appearing changes it. A missing
  /// directory is rejected and recorded as absent, so its listing changes when it appears.
  @Test
  void emptyAndMissingDirectoryListings() throws IOException {
    Path listing = dir.toAbsolutePath().resolve("*.zip");
    assertThat(files.list(dir, ".zip")).isEmpty();
    assertThat(files.snapshot().files().get(listing))
        .isEqualTo(new ConfigFiles.Fingerprint(null, 0, Map.of()));
    Path missing = dir.resolve("missing");
    ConfigFiles other = new ConfigFiles();
    assertThatThrownBy(() -> other.list(missing, ".zip")).isInstanceOf(NoSuchFileException.class);
    assertThat(other.snapshot().files())
        .containsExactly(
            Map.entry(missing.toAbsolutePath().resolve("*.zip"), ConfigFiles.Fingerprint.ABSENT));
    Files.createDirectory(missing);
    assertThat(other.snapshot().unchanged()).isFalse();
  }

  /// Files of a component taken over from the previous build are added, a file this build read
  /// itself keeps its own fingerprint
  @Test
  void recordAllAddsTakenOverFiles() throws IOException {
    Path file = Files.writeString(dir.resolve("x.pem"), "x");
    Path absolute = file.toAbsolutePath();
    files.record(file);
    ConfigFiles.Snapshot before = files.snapshot();
    ConfigFiles taken = new ConfigFiles();
    taken.recordAll(before);
    assertThat(taken.snapshot()).isEqualTo(before);
    replace(file, "changed");
    ConfigFiles next = new ConfigFiles();
    next.read(file);
    next.recordAll(before);
    assertThat(next.snapshot().files().get(absolute))
        .isEqualTo(ConfigFiles.Fingerprint.of(absolute))
        .isNotEqualTo(before.files().get(absolute));
  }

  @Test
  void inlineSecretReadsNoFile() {
    assertThat(files.secret(SecretConfig.builder().value("inline").build())).isEqualTo("inline");
    assertThat(files.snapshot().files()).isEmpty();
  }

  String secretFile(String content) throws IOException {
    Path file = Files.writeString(dir.resolve("token"), content);
    return files.secret(SecretConfig.builder().file(file.toString()).build());
  }

  /// One final line break, as `echo` or an editor adds it, is removed
  @Test
  void secretFileIsReadWithoutTheFinalLineBreakAndRecorded() throws IOException {
    assertThat(secretFile("top-secret\n")).isEqualTo("top-secret");
    assertThat(files.snapshot().files()).containsOnlyKeys(dir.resolve("token").toAbsolutePath());
    assertThat(secretFile("top-secret\r\n")).isEqualTo("top-secret");
    assertThat(secretFile("top-secret")).isEqualTo("top-secret");
  }

  /// Other characters are kept, so a secret moved from inline to a file keeps its value
  @Test
  void secretFileKeepsOtherWhitespace() throws IOException {
    assertThat(secretFile("top secret \t\n")).isEqualTo("top secret \t");
    assertThat(secretFile("top-secret\n\n")).isEqualTo("top-secret\n");
  }

  /// A broken rotation is rejected, so the last working secret stays active
  @Test
  void emptySecretFileIsRejected() {
    for (String content : new String[] {"", "\n", "\r\n", "  \n"}) {
      assertThatThrownBy(() -> secretFile(content))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("Secret file is empty: " + dir.resolve("token"));
    }
  }

  @Test
  void missingSecretFileIsRejected() {
    String missing = dir.resolve("missing").toString();
    assertThatThrownBy(() -> files.secret(SecretConfig.builder().file(missing).build()))
        .isInstanceOf(UncheckedIOException.class)
        .hasMessageContaining("Cannot read secret file: " + missing);
  }
}
