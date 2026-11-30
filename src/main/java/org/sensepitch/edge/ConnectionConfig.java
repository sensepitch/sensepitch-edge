package org.sensepitch.edge;

import lombok.Builder;

/// @param receiveTimeoutSeconds the timeout for receiving the HTTP request, the message the client
///   sends; when it passes, the request is aborted with a status 408 response. It is a total for
///   the head: the wait for the head and receiving it are one total of this time, from the
///   connection (the TLS handshake counts into it) or from the end of the previous response on a
///   keep-alive connection. There is no separate head timeout, and only a complete head counts,
///   so sending it byte by byte does not move the timeout. For the body it is an idle timeout:
///   every part moves it, so a slow upload is bounded by `minReceiveBodyBytesPerSecond` and
///   `receiveBodyTimeoutSeconds`. The
///   `Keep-Alive: timeout=` header of a response advertises it.
/// @param sendTimeoutSeconds the idle timeout for sending the response: when the client takes no
///   byte of the response within this time, the request is aborted; the stall is noticed up to
///   twice this time after the last byte, see [IngressTimeoutHandler]. There is no total for
///   sending. It also ends a response whose upstream stops sending data.
/// @param httpResponseTimeoutSeconds the time from the end of the HTTP request, the message the
///   client sends, until the HTTP response, the message the client gets, starts. When it has not
///   started by then, the request is aborted with a status 504 response. It covers neither
///   receiving the HTTP request nor sending the response, which `sendTimeoutSeconds` bounds, so
///   it is no timeout for the whole request.
/// @param receiveBodyTimeoutSeconds the total time to receive the body of the HTTP request, the
///   message the client sends, counted from its complete head; only for an HTTP request with a
///   body. When the body is not complete by then and no response has started, the request is
///   aborted with a status 408 response and the connection is closed. Unlike
///   `receiveTimeoutSeconds`, receiving does not move it, so a client that trickles the body cannot
///   hold the connection and an upstream connection open without end. It covers only the body: the
///   head is bounded by `receiveTimeoutSeconds`, the response by `httpResponseTimeoutSeconds` and
///   `sendTimeoutSeconds`. Default 300, so a body of about 300 MB at 1 MB/s fits, `0` switches it
///   off; before 2026-11-30 it was off by default.
/// @param minReceiveBodyBytesPerSecond the minimum average rate in bytes per second at which the
///   body of the HTTP request, the message the client sends, must arrive after
///   `receiveBodyGraceSeconds`; only for an HTTP request with a body. The body must be complete by
///   its complete head plus `receiveBodyGraceSeconds` plus the received body bytes divided by this
///   rate, like Apache's `mod_reqtimeout` `MinRate`. When it is not and no response has started,
///   the request is aborted with a status 408 response and the connection is closed. Unlike the
///   idle `receiveTimeoutSeconds`, a client that trickles the body slowly cannot hold the
///   connection and an upstream connection open. Only the time in which the edge reads from the
///   client counts: while the edge itself holds the reads, waiting for the upstream connect or for
///   an upstream that does not take the body fast enough, the deadline moves later. Default 500,
///   `0` switches it off.
/// @param receiveBodyGraceSeconds the time after the complete head before the minimum body rate
///   `minReceiveBodyBytesPerSecond` applies, default 20.
/// @param maxInitialLineLength the longest request line in bytes the HTTP codec accepts, on both
///   listeners; a longer one is answered with 414 (TLS listener, see [DecoderFailureHandler]) or
///   400 (plain HTTP listener). At least 1, default 4096, Netty's default. Lowering it does not
///   really help against attacks, see `maxHeaderSize`.
/// @param maxHeaderSize the largest request header in bytes, all header lines together, the HTTP
///   codec accepts, on both listeners; a larger one is answered with 431 (TLS listener) or 400
///   (plain HTTP listener). At least 1, default 8192, Netty's default. Lowering this or
///   `maxInitialLineLength` does not really help against attacks such as Slowloris: on the TLS
///   listener a client can make the edge buffer one incomplete TLS record of up to 16 KiB of
///   plaintext before the HTTP codec sees a byte, more than both defaults together. The client
///   chooses the record size, see `doc/design/slow-client-protection-draft.md`.
/// @param maxRequestBodyBytes the largest body of an HTTP request in bytes, the message the client
///   sends, on the TLS listener; `0` (default) is no limit. A `Content-Length` above it is answered
///   with 413 and `Connection: close` before any handler serves the request, so no upstream is
///   asked. A chunked body that grows above it ends the request: 413 and `Connection: close` while
///   no response has started, otherwise the connection is closed; the upstream never gets the end
///   of the body. Both are logged and counted with the outcome `request_too_large`, see
///   [RequestBodyLimitHandler].
/// @param lingerIdleSeconds a connection that is closed in stages after an answer to an incomplete
///   request, see [LingeringClose], is closed when the client sent nothing for this long. Default
///   2, like Apache httpd. `0` in any of the three linger keys switches the staged close off: such
///   a connection is closed at once, the client still sending gets a reset.
/// @param lingerTotalSeconds the staged close ends at the latest this long after it started,
///   default 10.
/// @param lingerMaxBytes the staged close ends when the client sent more than this many bytes after
///   the answer, which are dropped, default 2 MiB (2097152), like Tomcat's `maxSwallowSize`.
/// @author Jens Wilke
@Builder(toBuilder = true)
public record ConnectionConfig(
    int receiveTimeoutSeconds,
    int sendTimeoutSeconds,
    int httpResponseTimeoutSeconds,
    int receiveBodyTimeoutSeconds,
    int minReceiveBodyBytesPerSecond,
    int receiveBodyGraceSeconds,
    int maxInitialLineLength,
    int maxHeaderSize,
    long maxRequestBodyBytes,
    int lingerIdleSeconds,
    int lingerTotalSeconds,
    long lingerMaxBytes) {

  public static final ConnectionConfig DEFAULT =
      builder()
          .receiveTimeoutSeconds(30)
          .sendTimeoutSeconds(30)
          .httpResponseTimeoutSeconds(15)
          .receiveBodyTimeoutSeconds(300)
          .minReceiveBodyBytesPerSecond(500)
          .receiveBodyGraceSeconds(20)
          .build();

  /// Presets the decoder limits and the linger bounds so callers can keep specifying only the
  /// timeouts they need.
  public static Builder builder() {
    return new Builder()
        .maxInitialLineLength(4096)
        .maxHeaderSize(8192)
        .lingerIdleSeconds(2)
        .lingerTotalSeconds(10)
        .lingerMaxBytes(2L * 1024 * 1024);
  }

  public ConnectionConfig {
    if (receiveBodyTimeoutSeconds < 0) {
      throw new IllegalArgumentException(
          "receiveBodyTimeoutSeconds must be 0 (off) or positive, was "
              + receiveBodyTimeoutSeconds);
    }
    if (minReceiveBodyBytesPerSecond < 0) {
      throw new IllegalArgumentException(
          "minReceiveBodyBytesPerSecond must be 0 (off) or positive, was "
              + minReceiveBodyBytesPerSecond);
    }
    if (receiveBodyGraceSeconds < 0) {
      throw new IllegalArgumentException(
          "receiveBodyGraceSeconds must be 0 or positive, was " + receiveBodyGraceSeconds);
    }
    if (maxInitialLineLength < 1) {
      throw new IllegalArgumentException(
          "maxInitialLineLength must be at least 1, was " + maxInitialLineLength);
    }
    if (maxHeaderSize < 1) {
      throw new IllegalArgumentException("maxHeaderSize must be at least 1, was " + maxHeaderSize);
    }
    if (maxRequestBodyBytes < 0) {
      throw new IllegalArgumentException(
          "maxRequestBodyBytes must be 0 (off) or positive, was " + maxRequestBodyBytes);
    }
    if (lingerIdleSeconds < 0) {
      throw new IllegalArgumentException(
          "lingerIdleSeconds must be 0 (off) or positive, was " + lingerIdleSeconds);
    }
    if (lingerTotalSeconds < 0) {
      throw new IllegalArgumentException(
          "lingerTotalSeconds must be 0 (off) or positive, was " + lingerTotalSeconds);
    }
    if (lingerMaxBytes < 0) {
      throw new IllegalArgumentException(
          "lingerMaxBytes must be 0 (off) or positive, was " + lingerMaxBytes);
    }
  }
}
