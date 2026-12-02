package org.sensepitch.edge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Optional;

/// The times of the last successful download attempts of a source, kept in its
/// [DownloadSource#stateFile()], so the time stamp gauges and the refresh schedule of
/// [ScratchDownloads] survive a restart. A JSON object with ISO-8601 instants, readable by an
/// operator, e.g. `{"lastCheck":"2026-12-02T05:09:14Z","lastUpdate":"2026-12-01T18:00:00Z"}`.
///
/// @param lastCheck the last successful attempt, with a new or a current copy
/// @param lastUpdate the last attempt that renamed a new copy into place, `null` if not known
/// @author Jens Wilke
record DownloadState(Instant lastCheck, Instant lastUpdate) {

  static final String LAST_CHECK = "lastCheck";

  static final String LAST_UPDATE = "lastUpdate";

  /// Reads the state of a source
  ///
  /// @return empty if the file does not exist, e.g. before the first success
  /// @throws IOException if the file cannot be read or is no valid state
  static Optional<DownloadState> read(Path file) throws IOException {
    byte[] content;
    try {
      content = Files.readAllBytes(file);
    } catch (NoSuchFileException e) {
      return Optional.empty();
    }
    JsonNode root = new ObjectMapper().readTree(content);
    try {
      return Optional.of(
          new DownloadState(
              Instant.parse(root.path(LAST_CHECK).asText()),
              instantOrNull(root.path(LAST_UPDATE))));
    } catch (DateTimeParseException e) {
      throw new IOException("Invalid download state " + file + ": " + e.getMessage(), e);
    }
  }

  /// The instant of an optional field, for [#read]
  private static Instant instantOrNull(JsonNode node) {
    return node.isTextual() ? Instant.parse(node.asText()) : null;
  }

  /// Writes the state to a temporary file and renames it into place, so a reader never sees a
  /// half written file
  void write(Path file) throws IOException {
    ObjectNode root = new ObjectMapper().createObjectNode();
    root.put(LAST_CHECK, lastCheck.toString());
    if (lastUpdate != null) {
      root.put(LAST_UPDATE, lastUpdate.toString());
    }
    Path temporary = file.resolveSibling(file.getFileName() + ScratchDownloads.TEMPORARY_SUFFIX);
    try {
      Files.write(temporary, new ObjectMapper().writeValueAsBytes(root));
      Files.move(
          temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } finally {
      // renamed, it is gone
      Files.deleteIfExists(temporary);
    }
  }
}
