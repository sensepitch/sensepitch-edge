package org.sensepitch.edge;

import java.io.IOException;

/// Data the edge downloads into its scratch directory and refreshes there, see
/// [ScratchDownloads]. A new copy is written to a temporary file in the destination directory,
/// checked and renamed into place, so the edge never reads a half written or rejected file;
/// [ConfigFileWatcher] notices the rename and reloads. Implementations are records: equal
/// sources are the same download, so a reload keeps its schedule.
///
/// @author Jens Wilke
interface DownloadSource {

  /// The `source` label of `sensepitch_download_failures_total` and the name in the log
  String name();

  /// @return `true` if a copy exists, then the start needs no download
  boolean present();

  /// Downloads a new copy if the source has one and renames it into place, a current copy is
  /// kept. On a failure the copy in place stays as it was.
  ///
  /// @throws IOException if the download fails or the downloaded file is rejected; the message
  ///   of a [DownloadException] is logged, of other exceptions only the class
  /// @throws InterruptedException if [ScratchDownloads#close()] interrupts the download
  void refresh(DownloadClient client) throws IOException, InterruptedException;
}
