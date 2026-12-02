package org.sensepitch.edge;

import java.io.IOException;

/// A failed download of a [DownloadSource] whose message is safe to log: it names the HTTP status,
/// the class of the exception or why the downloaded file was rejected, never the URL, which may
/// carry the IPinfo token. [ScratchDownloads] logs only this message for it, and only the class
/// for any other exception.
///
/// @author Jens Wilke
public class DownloadException extends IOException {

  public DownloadException(String message) {
    super(message);
  }

  /// @param cause kept for a debugger, it is not logged
  public DownloadException(String message, Throwable cause) {
    super(message, cause);
  }
}
