package org.sensepitch.edge;

import io.netty.util.NettyRuntime;
import io.netty.util.internal.SystemPropertyUtil;
import java.nio.file.Files;
import java.nio.file.Path;

/// What configuration defaults may depend on besides the configuration itself, e.g. the default
/// of [OtlpConfig#maxConcurrentRequests()]. A config record whose defaults depend on it has a
/// `builder(ProxyEnvironment)`, which the configuration loaders prefer. Tests pass a fixed
/// environment to get the same values on every machine.
///
/// @param eventLoopThreads threads of an event loop group without explicit size, the number of
///   event loops of the [Proxy]
/// @param defaultScratchDirectory the default of [ProcessConfig#scratchDirectory()],
///   `$HOME/.cache/sensepitch` if it is writable, else `null`, see
///   [#defaultScratchDirectory(String)]
/// @author Jens Wilke
public record ProxyEnvironment(int eventLoopThreads, String defaultScratchDirectory) {

  /// The default scratch directory below the home directory
  static final String SCRATCH_BELOW_HOME = ".cache/sensepitch";

  /// Without a default scratch directory, so a test never downloads from the internet
  public ProxyEnvironment(int eventLoopThreads) {
    this(eventLoopThreads, null);
  }

  /// The environment of this JVM: the event loop threads as Netty's `MultithreadEventLoopGroup`
  /// computes them, the system property `io.netty.eventLoopThreads` or two per processor, and
  /// the scratch directory below the environment variable `HOME`
  public static ProxyEnvironment current() {
    return new ProxyEnvironment(
        Math.max(
            1,
            SystemPropertyUtil.getInt(
                "io.netty.eventLoopThreads", NettyRuntime.availableProcessors() * 2)),
        defaultScratchDirectory(System.getenv("HOME")));
  }

  /// `<home>/.cache/sensepitch` if it is a writable directory, or could be created: its nearest
  /// existing ancestor is a writable directory. Nothing is created here, the first download
  /// does it.
  ///
  /// @param home the home directory, `null` or blank if unknown, as in the test JVMs, see
  ///   `pom.xml`
  /// @return `null` if there is no home or the directory cannot be written
  static String defaultScratchDirectory(String home) {
    if (home == null || home.isBlank()) {
      return null;
    }
    Path directory = Path.of(home).resolve(SCRATCH_BELOW_HOME);
    Path existing = directory;
    while (existing != null && !Files.exists(existing)) {
      existing = existing.getParent();
    }
    return existing != null && Files.isDirectory(existing) && Files.isWritable(existing)
        ? directory.toString()
        : null;
  }
}
