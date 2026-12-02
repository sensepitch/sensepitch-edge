package org.sensepitch.edge;

import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

/// The files a configuration references, read while the configuration is applied: TLS keys and
/// certificates, secrets, response pages, the IP databases and the known crawler zips. All reads of
/// such files go through here, a file a library opens itself, e.g. an IP database, is announced
/// with [#record(Path)], the files of a directory are listed with [#list(Path, String)].
///
/// Each file is recorded with its [Fingerprint] taken before it is read, so a change during or
/// after the read is visible later. [ConfigFileWatcher] watches the recorded files and reloads
/// when one changes, a component kept over a reload because its configuration is unchanged checks
/// [Snapshot#unchanged()] on its files, see [EdgeState] and [ReloadableRequestLogger].
///
/// One instance collects the files of one build of the configuration, on one thread. Locations
/// with a `classpath:` prefix are resources inside the jar and are not recorded. Relative paths
/// resolve against the working directory.
///
/// @author Jens Wilke
public final class ConfigFiles {

  /// Prefix of a location inside the jar
  static final String CLASSPATH_PREFIX = "classpath:";

  /// File name prefix of a recorded listing, `<directory>/*<suffix>`, see [#list(Path, String)]
  static final String LISTING_PREFIX = "*";

  /// Line breaks removed once from the end of a secret file
  private static final String LF = "\n";

  private static final String CRLF = "\r\n";

  /// Absolute path to its fingerprint, the first one recorded wins: if the file changed between
  /// two reads of the same build, the older fingerprint lets the watcher see the change
  private final Map<Path, Fingerprint> files = new LinkedHashMap<>();

  /// The collector of the build this one is a component of, see [#component()], `null` for the
  /// build's own collector
  private final ConfigFiles build;

  /// The collector of one build of the configuration
  public ConfigFiles() {
    this(null);
  }

  private ConfigFiles(ConfigFiles build) {
    this.build = build;
  }

  /// The files of one component of this build, e.g. one certificate bundle or one IP database.
  /// Each file read through it is recorded in its [#snapshot()] and in this collector at the same
  /// time: the next build can tell from the component's snapshot whether it can take the
  /// component over, and a failed read is recorded in the build as well, so a rejected
  /// configuration is tried again when the missing file appears.
  ConfigFiles component() {
    return new ConfigFiles(this);
  }

  /// Files read by a build or one of its components, see [#snapshot()]
  ///
  /// @param files absolute path to the fingerprint taken when the file was read
  public record Snapshot(Map<Path, Fingerprint> files) {

    /// Nothing read
    static final Snapshot EMPTY = new Snapshot(Map.of());

    /// Whether a component built from this snapshot can be kept: `true` if every file still has
    /// its fingerprint
    boolean unchanged() {
      for (Map.Entry<Path, Fingerprint> entry : files.entrySet()) {
        if (!Objects.equals(Fingerprint.of(entry.getKey()), entry.getValue())) {
          return false;
        }
      }
      return true;
    }
  }

  /// Last modification time, size and file key (the inode on Linux) of a file, following symbolic
  /// links. The file key changes when a Kubernetes ConfigMap or Secret volume swaps its `..data`
  /// link, the time and size when a file is rewritten in place. Cheaper than hashing the content,
  /// an IP database has tens of megabytes.
  ///
  /// A listing, see [ConfigFiles#list(Path, String)], has no time, the number of listed files as
  /// size and their names with their fingerprints as file key.
  ///
  /// @param fileKey `null` if the file system has none
  public record Fingerprint(FileTime lastModified, long size, Object fileKey) {

    /// A file that does not exist or cannot be read, e.g. in the middle of a replacement. A
    /// missing file is recorded with it, so the watcher notices when it appears.
    static final Fingerprint ABSENT = new Fingerprint(null, -1, null);

    /// @return the fingerprint, or [#ABSENT]
    static Fingerprint of(Path path) {
      String name = String.valueOf(path.getFileName());
      if (name.startsWith(LISTING_PREFIX)) {
        return ofListing(path.getParent(), name.substring(LISTING_PREFIX.length()));
      }
      try {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
        return new Fingerprint(
            attributes.lastModifiedTime(), attributes.size(), attributes.fileKey());
      } catch (IOException e) {
        return ABSENT;
      }
    }

    /// The fingerprint of a listing, a helper of [#of(Path)]
    ///
    /// @return [#ABSENT] if the directory cannot be listed
    private static Fingerprint ofListing(Path directory, String suffix) {
      try {
        Map<String, Fingerprint> listed = new HashMap<>();
        for (Path file : matchingFiles(directory, suffix)) {
          listed.put(file.getFileName().toString(), of(file));
        }
        return new Fingerprint(null, listed.size(), listed);
      } catch (IOException | UncheckedIOException e) {
        return ABSENT;
      }
    }
  }

  /// Reads a file fully and records it
  ///
  /// @throws IOException if the file cannot be read
  byte[] read(Path path) throws IOException {
    Path absolute = path.toAbsolutePath();
    recordAbsolute(absolute);
    return Files.readAllBytes(absolute);
  }

  /// Opens a location, a `classpath:` resource or a file, which is recorded. A file is read fully,
  /// the locations are small: keys, certificates and pages.
  ///
  /// @throws IOException if the location cannot be read
  InputStream open(String location) throws IOException {
    if (location.startsWith(CLASSPATH_PREFIX)) {
      String path = location.substring(CLASSPATH_PREFIX.length());
      if (path.startsWith("/")) {
        path = path.substring(1);
      }
      InputStream in = ConfigFiles.class.getClassLoader().getResourceAsStream(path);
      if (in == null) {
        throw new FileNotFoundException("Class path resource not found: " + path);
      }
      return in;
    }
    return new ByteArrayInputStream(read(Path.of(location)));
  }

  /// The secret: the value as configured, or the content of the file, which is recorded, without
  /// one final line break (`\n` or `\r\n`), as editors and `echo` add it. Other characters,
  /// also trailing spaces, are kept, so a secret moved from inline to a file keeps its value.
  ///
  /// @throws UncheckedIOException if the file cannot be read
  /// @throws IllegalArgumentException if the file is empty or holds only whitespace, so a broken
  ///   rotation is rejected and the last working secret stays active
  String secret(SecretConfig secret) {
    return secret.value() != null ? secret.value() : readSecretFile(secret.file());
  }

  /// Reads a secret file, for [#secret(SecretConfig)]
  private String readSecretFile(String file) {
    String content;
    try {
      content = new String(read(Path.of(file)), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException("Cannot read secret file: " + file, e);
    }
    if (content.endsWith(CRLF)) {
      content = content.substring(0, content.length() - CRLF.length());
    } else if (content.endsWith(LF)) {
      content = content.substring(0, content.length() - LF.length());
    }
    if (content.isBlank()) {
      throw new IllegalArgumentException("Secret file is empty: " + file);
    }
    return content;
  }

  /// Records a file that a library opens itself, e.g. an IP database
  ///
  /// @throws IOException if the file does not exist, so a wrong path is reported like a file read
  ///   here. It is recorded as [Fingerprint#ABSENT] nevertheless.
  void record(Path path) throws IOException {
    Path absolute = path.toAbsolutePath();
    if (recordAbsolute(absolute) == Fingerprint.ABSENT) {
      throw new NoSuchFileException(absolute.toString());
    }
  }

  /// Records a file that may not exist yet, e.g. a download whose first attempt failed, see
  /// [ScratchDownloads], so the file appearing later reloads the configuration
  void recordOptional(Path path) {
    recordAbsolute(path.toAbsolutePath());
  }

  /// Lists the regular files in a directory whose names end with `suffix`, following symbolic
  /// links, in the order of the names, and records the listing as `<directory>/*<suffix>`. Its
  /// fingerprint covers the listed files and theirs, so a file added, removed or replaced changes
  /// it, other files do not, e.g. one downloaded under a temporary name. [ConfigFileWatcher]
  /// watches the directory, the parent of the listing.
  ///
  /// @return the absolute paths of the files
  /// @throws IOException if the directory cannot be listed. It is recorded as
  ///   [Fingerprint#ABSENT] nevertheless.
  List<Path> list(Path directory, String suffix) throws IOException {
    Path absolute = directory.toAbsolutePath();
    recordAbsolute(absolute.resolve(LISTING_PREFIX + suffix));
    return matchingFiles(absolute, suffix);
  }

  /// The files of [#list(Path, String)], also for the fingerprint of the listing
  private static List<Path> matchingFiles(Path directory, String suffix) throws IOException {
    try (Stream<Path> entries = Files.list(directory)) {
      return entries
          .filter(Files::isRegularFile)
          .filter(path -> path.getFileName().toString().endsWith(suffix))
          .sorted()
          .toList();
    }
  }

  /// Takes the fingerprint before the file is read, for [#read(Path)] and [#record(Path)]. A
  /// missing file is recorded as well, so a rejected configuration that needs it is tried again
  /// when it appears, see [Proxy#referencedFiles()].
  ///
  /// @return the recorded fingerprint
  private Fingerprint recordAbsolute(Path absolute) {
    Fingerprint fingerprint = files.computeIfAbsent(absolute, Fingerprint::of);
    if (build != null) {
      build.files.putIfAbsent(absolute, fingerprint);
    }
    return fingerprint;
  }

  /// Records the files of a component taken over from the previous build, see [Snapshot#unchanged()]
  void recordAll(Snapshot taken) {
    taken.files().forEach(files::putIfAbsent);
  }

  /// @return the files recorded so far
  Snapshot snapshot() {
    return new Snapshot(Map.copyOf(files));
  }
}
