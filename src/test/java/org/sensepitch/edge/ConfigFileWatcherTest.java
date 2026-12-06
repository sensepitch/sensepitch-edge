package org.sensepitch.edge;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.sensepitch.edge.TestingParameters.EVENT_TIMEOUT;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.BindException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/// @author Jens Wilke
// alone: captures the log of all threads, the watcher logs from its own
@Isolated
class ConfigFileWatcherTest {

  @TempDir Path dir;

  final AtomicInteger reloads = new AtomicInteger();

  /// Keeps check notifications until the test can recheck its reload condition.
  private final Semaphore checkedEvents = new Semaphore(0);

  @AutoClose ConfigFileWatcher activeWatcher;

  /// While set, the worker thread waits here before its next check, see [#holdWorker]
  private volatile CountDownLatch workerRelease;

  /// Counted down when the worker reached the hold
  private final CountDownLatch workerHeld = new CountDownLatch(1);

  /// Signals after a check has finished, including any reload it caused. Holds the worker before
  /// a check while [#workerRelease] is set.
  ConfigFileWatcher watcher(Path file) {
    activeWatcher =
        new ConfigFileWatcher(file) {
          @Override
          void checkForChange() {
            CountDownLatch release = workerRelease;
            if (release != null
                && Thread.currentThread().getName().equals(ConfigFileWatcher.WORKER_NAME)) {
              workerHeld.countDown();
              OtlpLogDestinationTest.awaitQuietly(release);
            }
            super.checkForChange();
            checkedEvents.release();
          }
        };
    return activeWatcher;
  }

  /// Stops the worker thread before its next check, so it takes no further event until
  /// [#releaseWorker()]: a change of `dir` wakes it, and it waits in [#watcher(Path)]. The test can
  /// then change files and call the watcher without racing the worker.
  void holdWorker() throws IOException, InterruptedException {
    workerRelease = new CountDownLatch(1);
    Files.writeString(dir.resolve("wake-the-worker"), "");
    assertThat(workerHeld.await(EVENT_TIMEOUT.toNanos(), NANOSECONDS)).as("worker held").isTrue();
  }

  void releaseWorker() {
    CountDownLatch release = workerRelease;
    workerRelease = null;
    release.countDown();
  }

  /// Waits for the watched change instead of polling the reload count, then checks that the
  /// change caused exactly `expected` reloads, not more
  void awaitReload(String description, int expected) throws InterruptedException {
    awaitWatchedCondition(description, () -> reloads.get() >= expected);
    assertThat(reloads).hasValue(expected);
  }

  /// Like [awaitReload], for the `applied` counter of a callback that does not count `reloads`
  void awaitApplied(String description, FakeProxy proxy) throws InterruptedException {
    awaitWatchedCondition(description, () -> proxy.applied.get() >= 1);
  }

  /// Waits until the watcher has checked an event that made `condition` true, without polling.
  /// The test never drives the watcher here. A permit preserves a signal before the wait starts.
  void awaitWatchedCondition(String description, BooleanSupplier condition)
      throws InterruptedException {
    long deadline = System.nanoTime() + EVENT_TIMEOUT.toNanos();
    while (!condition.getAsBoolean()) {
      long remaining = deadline - System.nanoTime();
      if (remaining <= 0 || !checkedEvents.tryAcquire(remaining, NANOSECONDS)) {
        assertThat(condition.getAsBoolean()).as(description).isTrue();
        return;
      }
    }
  }

  /// Replaces the file by a rename, like editors and Kubernetes do
  void replace(Path file, String content) throws IOException {
    Path tmp = dir.resolve("tmp");
    Files.writeString(tmp, content);
    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }

  @RegisterExtension LogCapture logs = LogCapture.ofAllThreads();

  final List<String> loaded = new CopyOnWriteArrayList<>();

  /// The thread of each [load], to tell a reload of the watcher thread from one of the test
  final List<String> loadingThreads = new CopyOnWriteArrayList<>();

  ReloadResult load(String content) {
    loaded.add(content);
    loadingThreads.add(Thread.currentThread().getName());
    reloads.incrementAndGet();
    return ReloadResult.APPLIED;
  }

  static String complete(String yaml) {
    return yaml + ConfigFileWatcher.END_MARKER + "\n";
  }

  @Test
  void applicationShutdownTerminatesItsWatcher() throws Exception {
    Path file =
        Files.writeString(
            dir.resolve("edge.yaml"),
            MainTest.SITE_YAML.formatted(Loopback.freePort(), Loopback.freePort()));
    Set<Thread> before = Thread.getAllStackTraces().keySet();
    Main.Application app =
        Main.Application.create(
            new String[] {file.toString()}, Map.of(), new RequestLogCapture(), () -> {});
    Thread worker;
    try {
      worker = newWorkers(before).getFirst();
    } finally {
      app.shutdown().run();
    }
    app.shutdown().run();
    assertThat(worker.isAlive()).as("configuration watcher after shutdown").isFalse();
  }

  @Test
  void failedAdminStartupStopsTheWatcher() throws Exception {
    try (ServerSocket occupied = new ServerSocket(0)) {
      Path file =
          Files.writeString(
              dir.resolve("edge.yaml"),
              MainTest.SITE_YAML.formatted(Loopback.freePort(), occupied.getLocalPort()));
      Set<Thread> before = Thread.getAllStackTraces().keySet();
      assertThatThrownBy(
              () ->
                  Main.Application.create(
                      new String[] {file.toString()}, Map.of(), new RequestLogCapture(), () -> {}))
          .isInstanceOf(BindException.class);
      assertThat(newWorkers(before)).isEmpty();
    }
  }

  /// Identifies workers started by this isolated test, including during a failed startup.
  private static List<Thread> newWorkers(Set<Thread> before) {
    return Thread.getAllStackTraces().keySet().stream()
        .filter(
            thread ->
                !before.contains(thread) && thread.getName().equals(ConfigFileWatcher.WORKER_NAME))
        .toList();
  }

  @Test
  void interruptedCloseWaitsForPendingEvent() throws Exception {
    Path file = Files.writeString(dir.resolve("edge.yaml"), complete("a: 1\n"));
    Thread owner = Thread.currentThread();
    CountDownLatch event = new CountDownLatch(1);
    CompletableFuture<Void> release = new CompletableFuture<>();
    activeWatcher =
        new ConfigFileWatcher(file) {
          @Override
          void checkForChange() {
            if (Thread.currentThread() != owner) {
              event.countDown();
              release.join();
            }
            super.checkForChange();
          }
        };
    activeWatcher.start(this::load, Map::of);
    Files.writeString(file, complete("a: 2\n"));
    AtomicBoolean interruptPreserved = new AtomicBoolean();
    Thread closer =
        Thread.ofPlatform()
            .unstarted(
                () -> {
                  Thread.currentThread().interrupt();
                  activeWatcher.close();
                  interruptPreserved.set(Thread.currentThread().isInterrupted());
                });
    try {
      assertThat(event.await(EVENT_TIMEOUT.toNanos(), NANOSECONDS)).isTrue();
      closer.start();
      TestingParameters.await(
          "closer waiting for pending event",
          () ->
              closer.getState() == Thread.State.WAITING
                  && activeWatcher.watchedDirectories().isEmpty());
      assertThat(activeWatcher.forceReload().applied()).isFalse();
    } finally {
      release.complete(null);
    }
    assertThat(closer.join(EVENT_TIMEOUT)).isTrue();
    assertThat(interruptPreserved).isTrue();
    assertThat(reloads).hasValue(0);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void providerCloseFailureDuringFullOrPartialStartup(boolean registered) throws IOException {
    Path file = registered ? dir.resolve("edge.yaml") : dir.resolve("absent/edge.yaml");
    activeWatcher =
        new ConfigFileWatcher(file) {
          boolean failClose = true;

          @Override
          void closeWatchService() throws IOException {
            if (failClose) {
              failClose = false;
              throw new IOException("simulated close failure");
            }
            super.closeWatchService();
          }
        };
    Set<Thread> before = Thread.getAllStackTraces().keySet();
    if (registered) {
      activeWatcher.start(this::load, Map::of);
      assertThat(newWorkers(before)).hasSize(1);
    } else {
      assertThatThrownBy(() -> activeWatcher.start(this::load, Map::of))
          .isInstanceOf(java.nio.file.NoSuchFileException.class);
    }
    activeWatcher.close();
    assertThat(newWorkers(before)).isEmpty();
    assertThat(logs.messages(ConfigFileWatcher.class))
        .anyMatch(line -> line.contains("simulated close failure"));
  }

  @Test
  void closedBeforeStartCannotRegister() {
    ConfigFileWatcher watcher = watcher(dir.resolve("edge.yaml"));
    watcher.close();
    assertThatIllegalStateException().isThrownBy(() -> watcher.start(this::load, Map::of));
    assertThat(watcher.watchedDirectories()).isEmpty();
  }

  @Test
  void closedWatcherRejectsPendingAndForcedReloads() throws IOException {
    Path file = dir.resolve("edge.yaml");
    Files.writeString(file, complete("a: 1\n"));
    ConfigFileWatcher watcher = watcher(file);
    watcher.start(this::load, Map::of);
    assertThatIllegalStateException().isThrownBy(() -> watcher.start(this::load, Map::of));
    watcher.close();
    Files.writeString(file, complete("a: 2\n"));
    watcher.checkForChange();
    assertThat(watcher.forceReload().applied()).isFalse();
    assertThat(reloads).hasValue(0);
    assertThat(watcher.watchedDirectories()).isEmpty();
    assertThatIllegalStateException().isThrownBy(() -> watcher.start(this::load, Map::of));
  }

  @Test
  void waitingForAWatchEventReturnsAfterTheEvent() throws Exception {
    Path file = dir.resolve("config.yaml");
    Files.writeString(file, complete("a: 1\n"));
    ConfigFileWatcher watcher = watcher(file);
    watcher.start(this::load, Map::of);
    replace(file, complete("a: 2\n"));

    awaitReload("changed configuration loaded", 1);
    assertThat(loaded).containsExactly(complete("a: 2\n"));
    assertThat(loadingThreads)
        .as("reloaded by the watcher")
        .containsExactly(ConfigFileWatcher.WORKER_NAME);
  }

  @Test
  void reloadOnlyWhenContentChanged() throws Exception {
    Path file = dir.resolve("config.yaml");
    Files.writeString(file, complete("a: 1\n"));
    ConfigFileWatcher watcher = watcher(file);
    watcher.start(this::load, Map::of);
    assertThat(reloads).hasValue(0);
    replace(file, complete("a: 2\n"));
    awaitReload("reload after file change", 1);
    assertThat(loaded).containsExactly(complete("a: 2\n"));
    replace(file, complete("a: 2\n"));
    Files.writeString(dir.resolve("unrelated.txt"), "x");
    watcher.checkForChange();
    assertThat(reloads).hasValue(1);
  }

  @Test
  void changeBeforeStartIsPickedUp() throws IOException {
    Path file = dir.resolve("config.yaml");
    Files.writeString(file, complete("a: 1\n"));
    ConfigFileWatcher watcher = watcher(file);
    Files.writeString(file, complete("a: 2\n"));
    watcher.start(this::load, Map::of);
    assertThat(reloads).hasValue(1);
  }

  @Test
  void failingReloadIsLoggedAndRetriedOnNextChange() throws Exception {
    Path file = dir.resolve("config.yaml");
    Files.writeString(file, complete("a: 1\n"));
    ConfigFileWatcher watcher = watcher(file);
    watcher.start(
        content -> {
          reloads.incrementAndGet();
          throw new IllegalArgumentException("broken");
        },
        Map::of);
    replace(file, complete("a: 2\n"));
    awaitReload("reload after file change", 1);
    replace(file, complete("a: 3\n"));
    awaitReload("second reload attempt", 2);
  }

  @Test
  void incompleteFileIsNotReloadedUntilComplete() throws IOException {
    Path file = dir.resolve("config.yaml");
    Files.writeString(file, complete("a: 1\n"));
    ConfigFileWatcher watcher = watcher(file);
    watcher.start(this::load, Map::of);
    // content like a file that is written in place and read in the middle. Replaced atomically:
    // an in-place write exposes the truncated, empty file to the watcher thread, which is
    // different incomplete content and logged once more
    replace(file, "a: 2\n");
    watcher.checkForChange();
    watcher.checkForChange();
    assertThat(watcher.forceReload().message()).contains("without #END");
    assertThat(reloads).hasValue(0);
    assertThat(logs.messages(ConfigFileWatcher.class))
        .filteredOn(m -> m.startsWith("Configuration file not reloaded"))
        .hasSize(2);
    Files.writeString(file, complete("a: 2\n"));
    watcher.checkForChange();
    assertThat(loaded).containsExactly(complete("a: 2\n"));
  }

  @Test
  void forceReloadsUnchangedContent() throws IOException {
    Path file = dir.resolve("config.yaml");
    Files.writeString(file, complete("a: 1\n"));
    ConfigFileWatcher watcher = watcher(file);
    watcher.start(this::load, Map::of);
    assertThat(watcher.forceReload()).isEqualTo(ReloadResult.APPLIED);
    assertThat(loaded).containsExactly(complete("a: 1\n"));
  }

  /// The files the last applied configuration read, as [Proxy#referencedFiles()] returns them
  volatile Map<Path, ConfigFiles.Fingerprint> referenced = Map.of();

  /// Reads the file like a configuration referencing it, then applies the content
  ReloadResult loadReading(Path referencedFile, String content) {
    referenced = read(referencedFile);
    return load(content);
  }

  static Map<Path, ConfigFiles.Fingerprint> read(Path file) {
    ConfigFiles files = new ConfigFiles();
    try {
      files.read(file);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return files.snapshot().files();
  }

  /// Configuration file and the secret it references, the configuration read the secret
  ConfigFileWatcher startWithSecret(Path file, Path secret) throws IOException {
    Files.writeString(file, complete("a: 1\n"));
    Files.writeString(secret, "old-secret");
    ConfigFileWatcher watcher = watcher(file);
    referenced = read(secret);
    watcher.start(content -> loadReading(secret, content), () -> referenced);
    assertThat(reloads).hasValue(0);
    return watcher;
  }

  @Test
  void referencedFileChangeReloadsUnchangedConfigOnce() throws Exception {
    Path secret = dir.resolve("secret.txt");
    ConfigFileWatcher watcher = startWithSecret(dir.resolve("config.yaml"), secret);
    replace(secret, "new-secret");
    // the watcher thread may have reloaded already, then this finds no change
    watcher.checkForChange();
    watcher.checkForChange();
    assertThat(loaded).containsExactly(complete("a: 1\n"));
    assertThat(referenced).isEqualTo(read(secret));
  }

  @Test
  void referencedFileInOtherDirectoryIsWatched() throws Exception {
    Path secret = Files.createDirectory(dir.resolve("secrets")).resolve("token");
    startWithSecret(dir.resolve("config.yaml"), secret);
    Files.move(
        Files.writeString(dir.resolve("secrets/tmp"), "new-secret"),
        secret,
        StandardCopyOption.REPLACE_EXISTING,
        StandardCopyOption.ATOMIC_MOVE);
    awaitReload("reload after file change", 1);
  }

  /// A rejected reload, e.g. of a renewed certificate whose key is not written yet, is tried
  /// again when the file changes again, not on every event
  @Test
  void rejectedReloadIsRetriedOnTheNextChangeOfAReferencedFile() throws Exception {
    Path file = dir.resolve("config.yaml");
    Path secret = dir.resolve("secret.txt");
    Files.writeString(file, complete("a: 1\n"));
    Files.writeString(secret, "old-secret");
    ConfigFileWatcher watcher = watcher(file);
    watcher.start(
        content -> {
          reloads.incrementAndGet();
          return ReloadResult.rejected("key does not match");
        },
        () -> read(secret));
    replace(secret, "half-written");
    watcher.checkForChange();
    watcher.checkForChange();
    assertThat(reloads).hasValue(1);
    replace(secret, "complete");
    watcher.checkForChange();
    assertThat(reloads).hasValue(2);
  }

  /// Stands in for the proxy: the configuration reads the secret file, a missing file rejects
  /// it. Reports the files like [Proxy#referencedFiles()], after a rejection with those of the
  /// rejected configuration.
  static class FakeProxy {
    final Path secret;
    final AtomicInteger attempts = new AtomicInteger();
    final AtomicInteger applied = new AtomicInteger();
    volatile Map<Path, ConfigFiles.Fingerprint> active = Map.of();
    volatile Map<Path, ConfigFiles.Fingerprint> candidate = Map.of();

    FakeProxy(Path secret) {
      this.secret = secret;
    }

    ReloadResult reload(String content) {
      attempts.incrementAndGet();
      ConfigFiles files = new ConfigFiles();
      try {
        files.read(secret);
      } catch (IOException e) {
        candidate = files.snapshot().files();
        return ReloadResult.rejected("missing secret");
      }
      active = files.snapshot().files();
      candidate = Map.of();
      applied.incrementAndGet();
      return ReloadResult.APPLIED;
    }

    Map<Path, ConfigFiles.Fingerprint> referencedFiles() {
      Map<Path, ConfigFiles.Fingerprint> files = new HashMap<>(active);
      files.putAll(candidate);
      return files;
    }
  }

  /// A configuration rejected because a file it needs is missing is tried again when the file
  /// appears, without touching the configuration file again
  @Test
  void creatingTheMissingFileOfARejectedConfigurationRetriesTheReload() throws Exception {
    Path file = dir.resolve("config.yaml");
    Files.writeString(file, complete("a: 1\n"));
    Path secret = Files.createDirectory(dir.resolve("secrets")).resolve("token");
    FakeProxy proxy = new FakeProxy(secret);
    ConfigFileWatcher watcher = watcher(file);
    watcher.start(proxy::reload, proxy::referencedFiles);
    replace(file, complete("a: 2\n"));
    watcher.checkForChange();
    watcher.checkForChange();
    assertThat(proxy.attempts).as("rejected once, not on every event").hasValue(1);
    assertThat(proxy.applied).hasValue(0);
    Files.move(
        Files.writeString(dir.resolve("secrets/tmp"), "secret"),
        secret,
        StandardCopyOption.ATOMIC_MOVE);
    awaitApplied("reload of created secret", proxy);
    assertThat(proxy.attempts).hasValue(2);
  }

  /// A deleted directory loses its registration, a reload attempt registers it again. The worker
  /// is held meanwhile, so the reload finds the key of the deleted directory still registered and
  /// replaces it, which the worker would otherwise drop first in some runs; the stale key the
  /// worker takes afterwards must not remove the new registration.
  @Test
  void deletedAndRecreatedDirectoryIsWatchedAgain() throws Exception {
    Path secrets = Files.createDirectory(dir.resolve("secrets"));
    Path secret = secrets.resolve("token");
    ConfigFileWatcher watcher = startWithSecret(dir.resolve("config.yaml"), secret);
    holdWorker();
    try {
      Files.delete(secret);
      Files.delete(secrets);
      Files.createDirectory(secrets);
      Files.writeString(secret, "recreated");
      assertThat(watcher.forceReload()).isEqualTo(ReloadResult.APPLIED);
    } finally {
      releaseWorker();
    }
    assertThat(watcher.watchedDirectories()).contains(secrets.toAbsolutePath());
    // the held check of the worker finds no change, the forced reload took the new state
    int before = reloads.get();
    Files.move(
        Files.writeString(secrets.resolve("tmp"), "rotated"),
        secret,
        StandardCopyOption.REPLACE_EXISTING,
        StandardCopyOption.ATOMIC_MOVE);
    awaitReload("reload after directory recreation", before + 1);
  }

  /// A watched directory that is deleted invalidates its key; the worker takes the key, finds it
  /// invalid and drops the registration. Nothing else removes it here: the referenced file is only
  /// missing, so no reload runs and registers again. Before, only
  /// [#deletedAndRecreatedDirectoryIsWatchedAgain] reached this path, and only when the watch
  /// service queued the old key before the forced reload cancelled it, so its coverage varied
  /// between runs on a loaded machine.
  @Test
  void deletedDirectoryLosesItsRegistration() throws Exception {
    Path secrets = Files.createDirectory(dir.resolve("secrets"));
    Path secret = secrets.resolve("token");
    ConfigFileWatcher watcher = startWithSecret(dir.resolve("config.yaml"), secret);
    assertThat(watcher.watchedDirectories()).contains(secrets.toAbsolutePath());
    Files.delete(secret);
    Files.delete(secrets);
    awaitWatchedCondition(
        "registration of the deleted directory dropped",
        () -> !watcher.watchedDirectories().contains(secrets.toAbsolutePath()));
    assertThat(reloads).hasValue(0);
  }

  /// The directory of a file no longer referenced is unregistered, the configuration's is kept
  @Test
  void directoryNoLongerNeededIsUnregistered() throws Exception {
    Path first = Files.createDirectory(dir.resolve("first")).resolve("token");
    Path second = Files.createDirectory(dir.resolve("second")).resolve("token");
    Files.writeString(first, "one");
    Files.writeString(second, "two");
    Path file = dir.resolve("config.yaml");
    Files.writeString(file, complete("a: 1\n"));
    ConfigFileWatcher watcher = watcher(file);
    referenced = read(first);
    watcher.start(content -> loadReading(second, content), () -> referenced);
    assertThat(watcher.watchedDirectories())
        .containsExactlyInAnyOrder(dir.toAbsolutePath(), first.getParent().toAbsolutePath());
    assertThat(watcher.forceReload()).isEqualTo(ReloadResult.APPLIED);
    assertThat(watcher.watchedDirectories())
        .containsExactlyInAnyOrder(dir.toAbsolutePath(), second.getParent().toAbsolutePath());
  }

  @Test
  void deletedReferencedFileDoesNotReload() throws Exception {
    Path secret = dir.resolve("secret.txt");
    ConfigFileWatcher watcher = startWithSecret(dir.resolve("config.yaml"), secret);
    Files.delete(secret);
    watcher.checkForChange();
    assertThat(reloads).hasValue(0);
  }

  /// The configuration file in `dir/conf`, so `dir` itself is not watched for it
  Path confFile() throws IOException {
    Path file = Files.createDirectory(dir.resolve("conf")).resolve("config.yaml");
    Files.writeString(file, complete("a: 1\n"));
    return file;
  }

  /// Starts a watcher whose next configuration is rejected because `secret` is missing, as for a
  /// host added to `listen.hosts` before its Let's Encrypt directory exists, and checks that the
  /// nearest existing ancestor of the missing directory is watched, `dir`, logged once
  FakeProxy rejectedForMissingDirectory(Path file, Path secret) throws Exception {
    FakeProxy proxy = new FakeProxy(secret);
    ConfigFileWatcher watcher = watcher(file);
    watcher.start(proxy::reload, proxy::referencedFiles);
    replace(file, complete("a: 2\n"));
    watcher.checkForChange();
    watcher.checkForChange();
    assertThat(proxy.attempts).as("rejected once, not on every event").hasValue(1);
    assertThat(proxy.applied).hasValue(0);
    assertThat(watcher.watchedDirectories())
        .containsExactlyInAnyOrder(file.getParent(), dir.toAbsolutePath());
    assertThat(logs.messages(ConfigFileWatcher.class))
        .filteredOn(m -> m.contains(" does not exist, watching " + dir.toAbsolutePath()))
        .hasSize(1);
    return proxy;
  }

  /// A missing directory created after the rejected reload, one level after the other with the
  /// file written last, retries the reload; the ancestor is unregistered once the directory
  /// itself is watched
  @Test
  void createdDirectoryOfARejectedConfigurationRetriesTheReload() throws Exception {
    Path file = confFile();
    Path host = dir.resolve("certs/host");
    Path secret = host.resolve("secret.txt");
    FakeProxy proxy = rejectedForMissingDirectory(file, secret);
    Files.createDirectory(dir.resolve("certs"));
    Files.createDirectory(host);
    Files.move(Files.writeString(host.resolve("tmp"), "secret"), secret, ATOMIC_MOVE);
    awaitApplied("reload after the directory and the file were created", proxy);
    assertThat(proxy.attempts).hasValue(2);
    assertThat(activeWatcher.watchedDirectories())
        .containsExactlyInAnyOrder(file.getParent(), host.toAbsolutePath());
  }

  /// A missing directory created after the walk found its ancestor, before the ancestor is
  /// registered: that registration sees no event for it, so the next level is checked right
  /// after and the directory itself is watched. The seam creates the directory at that moment;
  /// before, only a race in the full gate reached this step, in 17 of 25 loaded runs.
  @Test
  void directoryCreatedWhileItsAncestorIsRegisteredIsWatched() throws Exception {
    Path file = Files.writeString(dir.resolve("config.yaml"), complete("a: 1\n"));
    Path certs = Files.createDirectory(dir.resolve("certs"));
    Path host = certs.resolve("host");
    Path secret = host.resolve("secret.txt");
    activeWatcher =
        new ConfigFileWatcher(file) {
          @Override
          boolean isDirectory(Path directory) {
            if (directory.equals(host.toAbsolutePath()) && !Files.exists(host)) {
              try {
                Files.createDirectory(host);
              } catch (IOException e) {
                throw new UncheckedIOException(e);
              }
              return false;
            }
            return super.isDirectory(directory);
          }
        };
    activeWatcher.start(this::load, () -> Map.of(secret, ConfigFiles.Fingerprint.ABSENT));
    assertThat(activeWatcher.watchedDirectories())
        .containsExactlyInAnyOrder(dir.toAbsolutePath(), host.toAbsolutePath());
    assertThat(logs.messages(ConfigFileWatcher.class))
        .noneMatch(m -> m.contains(" does not exist, watching "));
  }

  /// The directory and its file appear in one step, renamed into place like a prepared directory
  @Test
  void directoryRenamedIntoPlaceRetriesTheReload() throws Exception {
    Path file = confFile();
    Path secret = dir.resolve("certs/host/secret.txt");
    FakeProxy proxy = rejectedForMissingDirectory(file, secret);
    Path prepared = Files.createDirectories(dir.resolve("prepared/host"));
    Files.writeString(prepared.resolve("secret.txt"), "secret");
    Files.move(dir.resolve("prepared"), dir.resolve("certs"), ATOMIC_MOVE);
    awaitApplied("reload after the directory was renamed into place", proxy);
    assertThat(proxy.attempts).hasValue(2);
    assertThat(activeWatcher.watchedDirectories())
        .containsExactlyInAnyOrder(file.getParent(), secret.getParent().toAbsolutePath());
  }

  /// The directory is created first and watched without a reload attempt, the file written later
  /// is seen through the new registration
  @Test
  void fileWrittenIntoTheCreatedDirectoryRetriesTheReload() throws Exception {
    Path file = confFile();
    Path host = dir.resolve("certs/host");
    Path secret = host.resolve("secret.txt");
    FakeProxy proxy = rejectedForMissingDirectory(file, secret);
    Files.createDirectories(host);
    awaitWatchedCondition(
        "created directory watched",
        () -> activeWatcher.watchedDirectories().contains(host.toAbsolutePath()));
    assertThat(proxy.attempts).as("no attempt while the file is missing").hasValue(1);
    assertThat(activeWatcher.watchedDirectories()).doesNotContain(dir.toAbsolutePath());
    Files.move(Files.writeString(host.resolve("tmp"), "secret"), secret, ATOMIC_MOVE);
    awaitApplied("reload after the file was written", proxy);
    assertThat(proxy.attempts).hasValue(2);
  }

  /// A directory that exists but cannot be watched, here without read permission, is logged and
  /// left out
  @Test
  void unreadableDirectoryIsLoggedAndNotWatched() throws Exception {
    Path file = dir.resolve("config.yaml");
    Files.writeString(file, complete("a: 1\n"));
    Path locked = Files.createDirectory(dir.resolve("locked"));
    Path secret = locked.resolve("secret.txt");
    ConfigFileWatcher watcher = watcher(file);
    Files.setPosixFilePermissions(locked, Set.of());
    try {
      watcher.start(
          this::load,
          () -> Map.of(secret, new ConfigFiles.Fingerprint(FileTime.fromMillis(0), 0, null)));
      assertThat(logs.messages(ConfigFileWatcher.class))
          .anyMatch(m -> m.startsWith("Cannot watch directory of referenced file " + secret));
      assertThat(watcher.watchedDirectories()).containsExactly(dir.toAbsolutePath());
    } finally {
      Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"));
    }
  }

  @Test
  void configMapSymlinkSwapIsDetected() throws Exception {
    Path first = Files.createDirectory(dir.resolve("..data_v1"));
    Files.writeString(first.resolve("config.yaml"), complete("a: 1\n"));
    Path current = dir.resolve("..data");
    Files.createSymbolicLink(current, Path.of("..data_v1"));
    Path file = dir.resolve("config.yaml");
    Files.createSymbolicLink(file, Path.of("..data/config.yaml"));
    ConfigFileWatcher watcher = watcher(file);
    watcher.start(this::load, Map::of);
    assertThat(reloads).hasValue(0);
    Path second = Files.createDirectory(dir.resolve("..data_v2"));
    Files.writeString(second.resolve("config.yaml"), complete("a: 2\n"));
    Path newLink = dir.resolve("..data.new");
    Files.createSymbolicLink(newLink, Path.of("..data_v2"));
    Files.move(
        newLink, current, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    awaitReload("reload after file change", 1);
    assertThat(loaded).containsExactly(complete("a: 2\n"));
  }

  @Test
  void missingConfigFileIsRejected() throws Exception {
    Path missing = dir.resolve("missing.yaml");
    ConfigFileWatcher watcher = watcher(missing);
    watcher.start(this::load, Map::of);
    assertThat(watcher.forceReload().message()).contains("Cannot read configuration file");
    assertThat(reloads).hasValue(0);
  }

  @Test
  void endMarker() {
    assertThat(ConfigFileWatcher.hasEndMarker("a: 1\n#END")).isTrue();
    assertThat(ConfigFileWatcher.hasEndMarker("a: 1\n#END\n\n  \n")).isTrue();
    assertThat(ConfigFileWatcher.hasEndMarker("a: 1\r\n#END\r\n")).isTrue();
    assertThat(ConfigFileWatcher.hasEndMarker("a: 1\n")).isFalse();
    assertThat(ConfigFileWatcher.hasEndMarker("#END\na: 1\n")).isFalse();
    assertThat(ConfigFileWatcher.hasEndMarker("a: 1 #END\n")).isFalse();
    assertThat(ConfigFileWatcher.hasEndMarker("")).isFalse();
  }
}
