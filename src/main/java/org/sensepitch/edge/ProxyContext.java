package org.sensepitch.edge;

/// @author Jens Wilke
public interface ProxyContext {

  ProxyMetrics metrics();

  /// The environment the configuration defaults are derived from, see [ProxyEnvironment]
  ProxyEnvironment environment();

  /// The transport of the event loops, upstream channels must use the same, see [Transport]
  Transport transport();

  /// Whether the proxy serves HTTP/3 over QUIC, fixed at startup, see [QuicConfig#enable()]. A
  /// state build then builds the QUIC contexts as well, see [SslSetup].
  boolean quicEnabled();
}
