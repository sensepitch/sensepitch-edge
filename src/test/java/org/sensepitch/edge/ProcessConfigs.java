package org.sensepitch.edge;

import java.util.function.UnaryOperator;

/// Shortcuts for the nested shutdown settings in tests, e.g.
/// `.process(ProcessConfigs.shutdown(s -> s.timeoutMillis(100)))`.
///
/// @author Jens Wilke
final class ProcessConfigs {

  private ProcessConfigs() {}

  /// The default process settings with the shutdown changed
  static ProcessConfig shutdown(UnaryOperator<ShutdownConfig.Builder> change) {
    return shutdown(ProcessConfig.builder().build(), change);
  }

  /// `process` with its shutdown changed, the other shutdown values kept
  static ProcessConfig shutdown(
      ProcessConfig process, UnaryOperator<ShutdownConfig.Builder> change) {
    return process.toBuilder()
        .shutdown(change.apply(process.shutdown().toBuilder()).build())
        .build();
  }
}
