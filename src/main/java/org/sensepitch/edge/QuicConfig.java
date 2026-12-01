package org.sensepitch.edge;

import lombok.Builder;

/// HTTP/3 over QUIC to the clients, a UDP listener next to the TLS listener, see [QuicListener].
/// Off by default; all keys need a restart. See `doc/design/quic-http3.md`.
///
/// ```yaml
/// listen:
///   httpsPort: 17443
///   quic:
///     enable: true
///     advertisedPort: 443
/// ```
///
/// @param enable binds the UDP listener and announces it with an `Alt-Svc` header on the
///   responses of the TLS listener. Default `false`.
/// @param port the UDP port to bind, on `listen.address`. Default `listen.httpsPort`, set when
///   [ListenConfig] is built, so the same port number serves TCP and UDP.
/// @param advertisedPort the UDP port the clients reach, sent in the `Alt-Svc` header. Default
///   `port`. Set it when the listener is published on another port, e.g. a Kubernetes `hostPort`
///   443 in front of container port 17443.
/// @param maxConcurrentStreams the requests a client may have open at the same time on one QUIC
///   connection, each request is a stream. Default {@value #DEFAULT_MAX_CONCURRENT_STREAMS}, like
///   NGINX's `http3_max_concurrent_streams`.
/// @param maxPendingHandshakes the QUIC connections whose handshake is not complete yet, over all
///   clients. A new connection above it is closed at once and counted, so a flood of handshakes
///   is bounded without Retry. Default {@value #DEFAULT_MAX_PENDING_HANDSHAKES}.
/// @param handshakeTimeoutSeconds a QUIC connection whose handshake is not complete after this
///   time is closed and counted. Default {@value #DEFAULT_HANDSHAKE_TIMEOUT_SECONDS}.
/// @author Jens Wilke
@Builder(toBuilder = true)
public record QuicConfig(
    boolean enable,
    Integer port,
    Integer advertisedPort,
    int maxConcurrentStreams,
    int maxPendingHandshakes,
    int handshakeTimeoutSeconds) {

  public static final int DEFAULT_MAX_CONCURRENT_STREAMS = 128;
  public static final int DEFAULT_MAX_PENDING_HANDSHAKES = 1000;
  public static final int DEFAULT_HANDSHAKE_TIMEOUT_SECONDS = 10;

  /// Presets the defaults; `port` and `advertisedPort` stay unset, [ListenConfig.Builder#build()]
  /// derives them
  public static Builder builder() {
    return new Builder()
        .maxConcurrentStreams(DEFAULT_MAX_CONCURRENT_STREAMS)
        .maxPendingHandshakes(DEFAULT_MAX_PENDING_HANDSHAKES)
        .handshakeTimeoutSeconds(DEFAULT_HANDSHAKE_TIMEOUT_SECONDS);
  }

  public QuicConfig {
    checkPort("port", port);
    checkPort("advertisedPort", advertisedPort);
    checkPositive("maxConcurrentStreams", maxConcurrentStreams);
    checkPositive("maxPendingHandshakes", maxPendingHandshakes);
    checkPositive("handshakeTimeoutSeconds", handshakeTimeoutSeconds);
  }

  /// Rejects a port outside the UDP range, `null` is unset, a helper of the constructor
  private static void checkPort(String key, Integer port) {
    if (port != null && (port < 1 || port > ListenConfig.MAX_PORT)) {
      throw new IllegalArgumentException(
          key + " must be >= 1 and <= " + ListenConfig.MAX_PORT + ", was: " + port);
    }
  }

  /// Rejects a limit that would refuse everything, a helper of the constructor
  private static void checkPositive(String key, int value) {
    if (value < 1) {
      throw new IllegalArgumentException(key + " must be at least 1, was: " + value);
    }
  }
}
