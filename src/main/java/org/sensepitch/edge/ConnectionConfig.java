package org.sensepitch.edge;

import lombok.Builder;

/// @param readTimeoutSeconds if no input is received for the specified time, the request is aborted
///   with a status 408 response. The time starts when the TLS handshake was completed. Only
///   complete HTTP frames are recognized: the request head counts once it is complete, so sending
///   it byte by byte does not reset the timeout, but every piece of the body does. This timeout
///   applies also for keep alive connections. A slow upload is bounded by `requestTimeoutSeconds`.
/// @param writeTimeoutSeconds if the HTTP response or chunked content is not successfully written
///   within the specified time, the request is aborted. If the upstream server fails to send data
///   within the timeout, the request is aborted as well.
/// @param responseTimeoutSeconds if the HTTP response is not arriving within the defined time, the
///   request is aborted
/// @param requestTimeoutSeconds total time to receive the body of a request, counted from its
///   complete head. When the body is not complete by then and no response has started, the request
///   is aborted with a status 408 response and the connection is closed. Unlike
///   `readTimeoutSeconds`, receiving does not move it, so a client that trickles the body cannot
///   hold the connection and an upstream connection open without end. `0` switches it off.
/// @param maxInitialLineLength the longest request line in bytes the HTTP codec accepts, on both
///   listeners; a longer one is answered with 414 (TLS listener, see [DecoderFailureHandler]) or
///   400 (plain HTTP listener). At least 1, default 4096, Netty's default.
/// @param maxHeaderSize the largest request header in bytes, all header lines together, the HTTP
///   codec accepts, on both listeners; a larger one is answered with 431 (TLS listener) or 400
///   (plain HTTP listener). At least 1, default 8192, Netty's default.
/// @author Jens Wilke
@Builder(toBuilder = true)
public record ConnectionConfig(
    int readTimeoutSeconds,
    int writeTimeoutSeconds,
    int responseTimeoutSeconds,
    int requestTimeoutSeconds,
    int maxInitialLineLength,
    int maxHeaderSize) {

  public static final ConnectionConfig DEFAULT =
      builder().readTimeoutSeconds(30).writeTimeoutSeconds(30).responseTimeoutSeconds(15).build();

  /// Presets the decoder limits so callers can keep specifying only the timeouts they need.
  public static Builder builder() {
    return new Builder().maxInitialLineLength(4096).maxHeaderSize(8192);
  }

  public ConnectionConfig {
    if (requestTimeoutSeconds < 0) {
      throw new IllegalArgumentException(
          "requestTimeoutSeconds must be 0 (off) or positive, was " + requestTimeoutSeconds);
    }
    if (maxInitialLineLength < 1) {
      throw new IllegalArgumentException(
          "maxInitialLineLength must be at least 1, was " + maxInitialLineLength);
    }
    if (maxHeaderSize < 1) {
      throw new IllegalArgumentException("maxHeaderSize must be at least 1, was " + maxHeaderSize);
    }
  }
}
