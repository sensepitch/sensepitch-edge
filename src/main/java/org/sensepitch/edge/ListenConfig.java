package org.sensepitch.edge;

import java.util.List;
import lombok.Builder;

/// @param ssl Default certificate to use if certificate is present that matches the host.
/// @param letsEncrypt expect keys and certificate be present in the file system using let's encrypt
///   directory layout, a key and certificate for each known host name. A known host whose files
///   are missing gets the default certificate until they appear, see [SslSetup].
/// @param letsEncryptPrefix Directory prefix for the let's encrypt keys and certificates. Default
///   is {@value #DEFAULT_LETS_ENCRYPT_PREFIX}.
/// @param address Local IP address or hostname to bind the proxy server to. Use `"0.0.0.0"` to bind
///   on all available IPv4 interfaces (the default), or `"::"` to bind the IPv6 wildcard; on a
///   dual-stack runtime, `"::"` accepts IPv4 clients as well and reports them as IPv4 addresses.
///
///   **IPv4 example:** `"192.168.1.100"`
///
///   **IPv6 wildcard example:** `"::"` — accepts IPv4 and IPv6 clients on a dual-stack runtime.
///   [java.net.InetSocketAddress] handles it natively.
///
///   In YAML configuration, IPv6 addresses **must be quoted** because colons are YAML special
///   characters:
///
///   ```yaml
///   listen:
///     address: "::1"
///     httpsPort: 17443
///   ```
///
///   Environment variable: `SENSEPITCH_EDGE_LISTEN_ADDRESS=192.168.1.100`
/// @param httpPort plain HTTP port for the HTTP to HTTPS forward, `0` disables the listener
///   (the default). When set, [Proxy] binds a second listener on the same `address` that
///   answers every request with a permanent redirect to the HTTPS URL on
///   [#effectiveRedirectHttpsPort()]. Default is {@value #DEFAULT_HTTP_PORT}.
/// @param redirectHttpsPort the HTTPS port the clients reach, used in the redirect of the plain
///   HTTP listener; `0` (the default) uses [#httpsPort()]. Set it when the listener is published on
///   another port, e.g. a Kubernetes Service or `hostPort` 443 in front of container port 17443:
///
///   ```yaml
///   listen:
///     httpsPort: 17443
///     httpPort: 17080
///     redirectHttpsPort: 443
///   ```
///
///   The port is left out of the redirect URL when it is `443`. Default is
///   {@value #DEFAULT_REDIRECT_HTTPS_PORT}.
/// @param quic HTTP/3 over QUIC, off by default, see [QuicConfig]. Its ports are derived from
///   [#httpsPort()] when the record is built, see [Builder#build()].
/// @author Jens Wilke
@Builder(toBuilder = true)
public record ListenConfig(
    ConnectionConfig connection,
    SslConfig ssl,
    boolean letsEncrypt,
    String letsEncryptPrefix,
    List<String> hosts,
    List<SniConfig> snis,
    String address,
    int httpsPort,
    int httpPort,
    int redirectHttpsPort,
    QuicConfig quic) {

  public static final String DEFAULT_LETS_ENCRYPT_PREFIX = "/etc/letsencrypt/live/";
  public static final String DEFAULT_BIND_ADDRESS = "0.0.0.0";
  public static final int DEFAULT_HTTPS_PORT = 17443;
  public static final int DEFAULT_HTTP_PORT = 0;
  public static final int DEFAULT_REDIRECT_HTTPS_PORT = 0;
  static final int MAX_PORT = 65535;

  public ListenConfig {
    if (httpPort < 0) {
      throw new IllegalArgumentException("httpPort must be >= 0, was: " + httpPort);
    }
    if (redirectHttpsPort < 0 || redirectHttpsPort > MAX_PORT) {
      throw new IllegalArgumentException(
          "redirectHttpsPort must be >= 0 and <= " + MAX_PORT + ", was: " + redirectHttpsPort);
    }
  }

  /// Presets the defaults. There is no `DEFAULT` instance: the configuration loader would start
  /// from its built `quic` ports, and a configured `httpsPort` would no longer move them, see
  /// [Builder#build()].
  public static Builder builder() {
    return new Builder()
        .address(DEFAULT_BIND_ADDRESS)
        .letsEncryptPrefix(DEFAULT_LETS_ENCRYPT_PREFIX)
        .httpsPort(DEFAULT_HTTPS_PORT)
        .httpPort(DEFAULT_HTTP_PORT)
        .redirectHttpsPort(DEFAULT_REDIRECT_HTTPS_PORT);
  }

  /// Completed by Lombok, which generates everything but [#build()]
  public static class Builder {

    /// Builds the record with the derived QUIC ports: an unset [QuicConfig#port()] is
    /// [ListenConfig#httpsPort()], an unset [QuicConfig#advertisedPort()] is the QUIC port. It
    /// crosses records, so it is set here and not by the [QuicConfig.Builder].
    public ListenConfig build() {
      QuicConfig derived = quic != null ? quic : QuicConfig.builder().build();
      if (derived.port() == null) {
        derived = derived.toBuilder().port(httpsPort).build();
      }
      if (derived.advertisedPort() == null) {
        derived = derived.toBuilder().advertisedPort(derived.port()).build();
      }
      return new ListenConfig(
          connection,
          ssl,
          letsEncrypt,
          letsEncryptPrefix,
          hosts,
          snis,
          address,
          httpsPort,
          httpPort,
          redirectHttpsPort,
          derived);
    }
  }

  /// The HTTPS port in the redirect of the plain HTTP listener: [#redirectHttpsPort()] when set,
  /// otherwise [#httpsPort()]
  public int effectiveRedirectHttpsPort() {
    return redirectHttpsPort != 0 ? redirectHttpsPort : httpsPort;
  }

  /// The key and certificate files of a host in the Let's Encrypt directory layout, see
  /// [#letsEncrypt()]. A wildcard uses the directory named for its suffix.
  public SslConfig letsEncryptSsl(String host) {
    SanitizeHostHandler.requireValidWildcard(host);
    String directory = letsEncryptPrefix + (host.startsWith("*.") ? host.substring(2) : host);
    return new SslConfig(directory + "/privkey.pem", directory + "/fullchain.pem");
  }
}
