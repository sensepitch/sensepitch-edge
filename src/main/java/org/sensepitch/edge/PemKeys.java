package org.sensepitch.edge;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// Parses the PEM key and certificate chain of a certificate bundle into JDK objects, for the
/// QUIC context, see [SslSetup]. The TLS context reads the PEM bytes itself; the QUIC context
/// builder takes no bytes, only files (which would read the files a second time, maybe of another
/// renewal) or JDK objects. Netty's own PEM reader for keys is not public.
///
/// It reads what Netty's PEM reader of the TLS context reads without BouncyCastle (not on the class
/// path): an unencrypted PKCS#8 key (`BEGIN PRIVATE KEY`), the form Let's Encrypt clients write,
/// of the algorithms Netty 4.2.21 tries, RSA, DSA and EC. So a key the TLS context accepted is
/// accepted here. A PKCS#1 (`BEGIN RSA PRIVATE KEY`) or SEC1 (`BEGIN EC PRIVATE KEY`) key is
/// refused by both; no password is configured, so an encrypted key is refused as well.
///
/// @author Jens Wilke
final class PemKeys {

  /// The algorithms tried, in this order, those of Netty's `SslContext.toPrivateKey`; the key data
  /// does not name its algorithm
  private static final List<String> KEY_ALGORITHMS = List.of("RSA", "DSA", "EC");

  private static final Pattern PKCS8_KEY =
      Pattern.compile("-----BEGIN PRIVATE KEY-----([A-Za-z0-9+/=\\s]+)-----END PRIVATE KEY-----");

  private PemKeys() {}

  /// The private key of a PEM file
  ///
  /// @throws IllegalArgumentException if the data holds no unencrypted PKCS#8 RSA, DSA or EC key
  static PrivateKey privateKey(byte[] pem) {
    Matcher matcher = PKCS8_KEY.matcher(new String(pem, StandardCharsets.US_ASCII));
    if (!matcher.find()) {
      throw new IllegalArgumentException("no unencrypted PKCS#8 key (BEGIN PRIVATE KEY)");
    }
    PKCS8EncodedKeySpec spec =
        new PKCS8EncodedKeySpec(Base64.getMimeDecoder().decode(matcher.group(1)));
    for (String algorithm : KEY_ALGORITHMS) {
      try {
        return keyFactory(algorithm).generatePrivate(spec);
      } catch (InvalidKeySpecException e) {
        // not this algorithm, try the next
      }
    }
    throw new IllegalArgumentException("the PKCS#8 key is neither an RSA, a DSA nor an EC key");
  }

  /// The certificates of a PEM file, the server certificate first in a chain like Let's Encrypt
  /// `fullchain.pem`
  ///
  /// @throws IllegalArgumentException if the data holds no valid certificate
  static X509Certificate[] certificates(byte[] pem) {
    try {
      return CertificateFactory.getInstance("X.509")
          .generateCertificates(new ByteArrayInputStream(pem))
          .stream()
          .map(X509Certificate.class::cast)
          .toArray(X509Certificate[]::new);
    } catch (CertificateException e) {
      throw new IllegalArgumentException("invalid certificate chain: " + e.getMessage(), e);
    }
  }

  /// The key factory of an algorithm of [#KEY_ALGORITHMS]. Excluded from the coverage report:
  /// every JDK provides `RSA`, `DSA` and `EC` key factories (`KeyFactory` doc of JDK 25, "Every
  /// implementation of the Java platform is required to support" them), so the `catch` cannot be
  /// reached.
  @ExcludeFromJacocoGeneratedReport
  private static KeyFactory keyFactory(String algorithm) {
    try {
      return KeyFactory.getInstance(algorithm);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
