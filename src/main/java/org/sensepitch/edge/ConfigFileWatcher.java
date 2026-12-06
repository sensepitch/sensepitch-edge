package org.sensepitch.edge;

import static java.nio.file.StandardWatchEventKinds.ENTRY_CREATE;
import static java.nio.file.StandardWatchEventKinds.ENTRY_DELETE;
import static java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/// Watches the configuration file and the files the active configuration read, and runs the
/// reload action when one of them changed.
///
/// A reload requires the end marker [#END_MARKER] as the last non-empty line, like APISIX does.
/// This detects a file that is read while it is still being written: a truncated YAML document
/// is often still valid, but misses sites or routes. A file without the marker is not reloaded,
/// so adding the marker enables live reload. Starting the proxy does not require it.
///
/// The parent directory is watched, not the file, because editors and Kubernetes ConfigMap
/// volumes replace the file by a rename or a symlink swap. The check runs right after an event,
/// without waiting for further events. A reload only happens if the content hash differs from
/// the last loaded content, so unrelated files in the directory, a touch without changes, or the
/// several events of one replacement trigger at most one reload.
///
/// The referenced files, e.g. TLS keys and certificates, secrets and IP databases, come from the
/// proxy after each reload attempt, see [Proxy#referencedFiles()], with the fingerprints taken
/// when the configuration read them. A changed fingerprint triggers a reload of the unchanged
/// configuration, e.g. for a certificate renewed by cert-manager. After a rejected reload they
/// include the files the rejected configuration tried to read, missing ones too, so fixing or
/// creating such a file retries the reload without touching the configuration file. An active
/// file that goes missing is ignored, it may be in the middle of a replacement. Like the content
/// of the configuration file, the fingerprints count as known once a reload was tried: a rejected
/// reload, e.g. of a certificate whose key is not written yet, is tried again when a file changes
/// again, not on every event.
///
/// Directories no longer needed are unregistered. The directories of the referenced files are
/// registered again on every reload attempt, so a directory deleted and created again is watched
/// again after the next attempt. A referenced file whose directory does not exist, e.g. the
/// Let's Encrypt directory of a host added before its certificate, has its nearest existing
/// ancestor watched instead. Every check first registers again what is not watched yet, one
/// level deeper each time a directory on the way appears, until the directory itself is watched;
/// a file written before that is still seen by its fingerprint. So a directory created after a
/// rejected reload retries it without `POST /reload`. An ancestor such as `/etc` may wake the
/// watcher more often; each such event only costs a check of the content hash and fingerprints.
///
/// A private lock guards the reload action, the known state and the watch registrations, and
/// serializes file reads and reload callbacks. The initial check from `start` reenters the same
/// lock.
///
/// @author Jens Wilke
public class ConfigFileWatcher implements AutoCloseable {

  private static final ProxyLogger LOG = ProxyLogger.get(ConfigFileWatcher.class);

  /// Last non-empty line of a complete configuration file, a YAML comment
  public static final String END_MARKER = "#END";

  static final String WORKER_NAME = "config-file-watcher";

  private final Object lock = new Object();

  private final Path file;

  // guarded by lock after construction
  private Function<String, ReloadResult> reloadAction;
  private Supplier<Map<Path, ConfigFiles.Fingerprint>> referencedFilesSource;
  private WatchService watchService;
  private Thread worker;
  private boolean closed;
  private byte[] lastHash;

  /// Hash of the last content rejected as incomplete, to log it only once
  private byte[] incompleteHash;

  /// The referenced files with their known fingerprints
  private Map<Path, ConfigFiles.Fingerprint> referencedFiles = Map.of();

  /// Directory to its registration with the watch service; an invalid key, e.g. of a deleted
  /// directory, is removed, so the next check registers the directory again
  private final Map<Path, WatchKey> watchKeys = new HashMap<>();

  /// Directories of referenced files that are not watched, missing or failed, and were logged, to
  /// log each only once until it is watched
  private final Set<Path> loggedDirectories = new HashSet<>();

  /// Reads the current content as the known state, so construct this before loading the
  /// configuration for the first time. A change in between triggers a reload after [#start].
  public ConfigFileWatcher(Path file) {
    this.file = file.toAbsolutePath();
    byte[] content = readOrNull();
    lastHash = content != null ? Digests.sha256(content) : null;
  }

  /// Starts watching in a daemon thread and checks for a change since construction.
  ///
  /// @param reloadAction parses the passed file content and activates the configuration
  /// @param referencedFiles the files the active configuration read, with their fingerprints when
  ///   they were read, see [Proxy#referencedFiles()]. Asked at the start and after each applied
  ///   reload.
  public void start(
      Function<String, ReloadResult> reloadAction,
      Supplier<Map<Path, ConfigFiles.Fingerprint>> referencedFiles)
      throws IOException {
    synchronized (lock) {
      if (closed || watchService != null) {
        throw new IllegalStateException("Configuration watcher can only be started once");
      }
      this.reloadAction = reloadAction;
      this.referencedFilesSource = referencedFiles;
      watchService = file.getFileSystem().newWatchService();
      watchKeys.put(
          file.getParent(),
          file.getParent().register(watchService, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE));
      takeReferencedFiles(true);
      WatchService service = watchService;
      worker = Thread.ofPlatform().name(WORKER_NAME).daemon().start(() -> watch(service));
      LOG.info(
          "Watching configuration file for changes, reload requires "
              + END_MARKER
              + " as last line: "
              + file);
      checkForChange();
    }
  }

  private void watch(WatchService watchService) {
    try {
      while (true) {
        WatchKey key = watchService.take();
        key.pollEvents();
        if (!key.reset()) {
          synchronized (lock) {
            watchKeys.values().remove(key);
          }
        }
        checkForChange();
      }
    } catch (ClosedWatchServiceException e) {
      // Closing the service wakes take() during application shutdown.
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /// Finishes any current reload, releases the registrations and waits for the worker to exit.
  /// Call from the owning thread, outside a reload callback, before stopping the proxy.
  @Override
  public void close() {
    Thread thread;
    synchronized (lock) {
      closed = true;
      thread = worker;
      if (watchService != null) {
        try {
          closeWatchService();
        } catch (IOException e) {
          LOG.warn("Cannot close configuration watch service: " + e);
          if (thread != null) {
            thread.interrupt();
          }
        }
        watchKeys.clear();
      }
    }
    // A worker with a pending event may need the reload lock before it reaches take() again.
    if (thread != null) {
      boolean interrupted = false;
      while (thread.isAlive()) {
        try {
          thread.join();
        } catch (InterruptedException e) {
          interrupted = true;
        }
      }
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /// Releases the provider's registrations. Overridden in tests to exercise a close I/O failure.
  void closeWatchService() throws IOException {
    watchService.close();
  }

  /// Reloads if the configuration file or a referenced file changed since the last reload and
  /// the configuration is complete.
  void checkForChange() {
    synchronized (lock) {
      reload(false);
    }
  }

  /// Reloads also if nothing changed, which re-reads the referenced files, e.g. via
  /// [AdminServer]. The content still needs the end marker. Call only after [#start].
  public ReloadResult forceReload() {
    synchronized (lock) {
      return reload(true);
    }
  }

  private ReloadResult reload(boolean force) {
    if (closed) {
      return ReloadResult.rejected("Configuration watcher closed");
    }
    if (!force && hasUnwatchedDirectory()) {
      watchDirectories();
    }
    byte[] content = readOrNull();
    if (content == null) {
      return ReloadResult.rejected("Cannot read configuration file: " + file);
    }
    byte[] hash = Digests.sha256(content);
    boolean configChanged = !Arrays.equals(hash, lastHash) && !Arrays.equals(hash, incompleteHash);
    Map<Path, ConfigFiles.Fingerprint> current = currentFingerprints();
    if (!force && !configChanged && current.equals(referencedFiles)) {
      return ReloadResult.rejected("Configuration file unchanged");
    }
    referencedFiles = current;
    String text = new String(content, StandardCharsets.UTF_8);
    if (!hasEndMarker(text)) {
      incompleteHash = hash;
      String reason =
          "Configuration file not reloaded, incomplete or without "
              + END_MARKER
              + " as last line: "
              + file;
      LOG.info(reason);
      return ReloadResult.rejected(reason);
    }
    lastHash = hash;
    ReloadResult result;
    try {
      result = reloadAction.apply(text);
    } catch (RuntimeException e) {
      LOG.error("Configuration reload failed, keeping the active configuration: " + e, e);
      result = ReloadResult.rejected("Configuration reload failed: " + e);
    }
    takeReferencedFiles(result.applied());
    return result;
  }

  /// The referenced files with their fingerprints now, a missing file keeps its known fingerprint,
  /// for the change check in [#reload(boolean)]
  private Map<Path, ConfigFiles.Fingerprint> currentFingerprints() {
    Map<Path, ConfigFiles.Fingerprint> current = new HashMap<>();
    referencedFiles.forEach(
        (path, known) -> {
          ConfigFiles.Fingerprint now = ConfigFiles.Fingerprint.of(path);
          current.put(path, now == ConfigFiles.Fingerprint.ABSENT ? known : now);
        });
    return current;
  }

  /// Takes the referenced files from the proxy as known state and watches their directories,
  /// after the start and after each reload attempt. The proxy reports also the files of a
  /// rejected configuration, so a fix of such a file retries the reload.
  ///
  /// @param applied after a rejected attempt, the fingerprints seen when it was tried win for the
  ///   files known before, otherwise the old fingerprints of the active configuration would
  ///   trigger the same attempt on every event
  private void takeReferencedFiles(boolean applied) {
    Map<Path, ConfigFiles.Fingerprint> taken = referencedFilesSource.get();
    if (!applied) {
      Map<Path, ConfigFiles.Fingerprint> merged = new HashMap<>(taken);
      merged.putAll(referencedFiles);
      taken = merged;
    }
    referencedFiles = taken;
    watchDirectories();
  }

  /// The directory of a referenced file, the key of its registration
  private static Path directoryOf(Path referenced) {
    return referenced.toAbsolutePath().getParent();
  }

  /// @return `true` if the directory of a referenced file is not registered, because it was
  ///   missing at the last attempt or its registration was dropped, see [#watch(WatchService)]
  private boolean hasUnwatchedDirectory() {
    for (Path referenced : referencedFiles.keySet()) {
      if (!watchKeys.containsKey(directoryOf(referenced))) {
        return true;
      }
    }
    return false;
  }

  /// Registers the directories of the configuration file and of the referenced files, or the
  /// nearest existing ancestor of a missing one, and unregisters the ones no longer needed
  private void watchDirectories() {
    Set<Path> needed = new HashSet<>();
    needed.add(file.getParent());
    for (Path referenced : referencedFiles.keySet()) {
      Path watched = watchDirectoryOrAncestor(referenced);
      if (watched != null) {
        needed.add(watched);
      }
    }
    watchKeys
        .entrySet()
        .removeIf(
            entry -> {
              if (needed.contains(entry.getKey())) {
                return false;
              }
              entry.getValue().cancel();
              return true;
            });
  }

  /// Registers the directory of `referenced`, or its nearest existing ancestor while it does not
  /// exist. After registering an ancestor, the next level is checked again: one created in
  /// between caused no event in the ancestor's registration, so it is registered right away.
  ///
  /// @return the registered directory, `null` if none could be registered
  private Path watchDirectoryOrAncestor(Path referenced) {
    Path directory = directoryOf(referenced);
    Path candidate = directory;
    // an absolute path, its root is a directory and ends the walk
    while (!isDirectory(candidate)) {
      candidate = candidate.getParent();
    }
    while (true) {
      try {
        register(candidate);
      } catch (IOException e) {
        // e.g. no read permission, or deleted since the check; the next check tries again
        if (loggedDirectories.add(directory)) {
          LOG.warn("Cannot watch directory of referenced file " + referenced + ": " + e);
        }
        return null;
      }
      if (candidate.equals(directory)) {
        loggedDirectories.remove(directory);
        return candidate;
      }
      Path next = directory.getRoot().resolve(directory.subpath(0, candidate.getNameCount() + 1));
      if (!isDirectory(next)) {
        if (loggedDirectories.add(directory)) {
          LOG.info(
              "Directory of referenced file "
                  + referenced
                  + " does not exist, watching "
                  + candidate
                  + " until it is created");
        }
        return candidate;
      }
      candidate = next;
    }
  }

  /// The existence check of the walk in [#watchDirectoryOrAncestor(Path)]. Overridden in tests
  /// to create a directory between this check and the registration of its ancestor, the race
  /// the check of the next level guards, which a test cannot hit reliably otherwise.
  boolean isDirectory(Path directory) {
    return Files.isDirectory(directory);
  }

  /// Registers `directory`, replacing an older key of it.
  ///
  /// Registered on every attempt, not only when the key is missing or invalid: a directory
  /// deleted and created again keeps a valid key for the deleted one until the watch service
  /// processes the deletion, asynchronously. Registering returns the same key for the same
  /// directory and a new one for a new directory.
  private void register(Path directory) throws IOException {
    WatchKey key = directory.register(watchService, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE);
    WatchKey replaced = watchKeys.put(directory, key);
    if (replaced != null && replaced != key) {
      replaced.cancel();
    }
  }

  /// The directories registered with the watch service, for tests
  Set<Path> watchedDirectories() {
    synchronized (lock) {
      return Set.copyOf(watchKeys.keySet());
    }
  }

  /// @return `true` if the last non-empty line is the [#END_MARKER]
  static boolean hasEndMarker(String content) {
    String[] lines = content.split("\n");
    for (int i = lines.length - 1; i >= 0; i--) {
      String line = lines[i].strip();
      if (!line.isEmpty()) {
        return line.equals(END_MARKER);
      }
    }
    return false;
  }

  /// @return the content, or `null` if the file cannot be read, e.g. in the middle of a
  ///   replacement. A later event triggers a check again.
  private byte[] readOrNull() {
    try {
      return Files.readAllBytes(file);
    } catch (IOException e) {
      LOG.info("Cannot read configuration file: " + e);
      return null;
    }
  }
}
