package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/// The keys and chains [PemKeys] reads for the QUIC context: those Netty's PEM reader of the TLS
/// context reads, see the class doc. The QUIC context built from them is tested in [SslSetupTest]
/// and over the wire in [QuicListenerIT].
///
/// @author Jens Wilke
class PemKeysTest {

  @Test
  void readsThePkcs8RsaKeyOfTheTestCertificate() throws IOException {
    PrivateKey key = PemKeys.privateKey(resource("ssl/test.key"));

    assertThat(key.getAlgorithm()).isEqualTo("RSA");
  }

  @ParameterizedTest
  @ValueSource(strings = {"DSA", "EC"})
  void readsTheOtherAlgorithmsOfNettysPemReader(String algorithm) throws Exception {
    byte[] pem = pkcs8Pem(generate(algorithm));

    assertThat(PemKeys.privateKey(pem).getAlgorithm()).isEqualTo(algorithm);
  }

  @Test
  void refusesAnotherAlgorithm() throws Exception {
    byte[] pem = pkcs8Pem(generate("Ed25519"));

    assertThatThrownBy(() -> PemKeys.privateKey(pem))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("the PKCS#8 key is neither an RSA, a DSA nor an EC key");
  }

  /// PKCS#1, which OpenSSL writes with `genrsa -traditional`, as Netty without BouncyCastle
  @Test
  void refusesAKeyThatIsNotPkcs8() {
    byte[] pem =
        "-----BEGIN RSA PRIVATE KEY-----\nAAAA\n-----END RSA PRIVATE KEY-----\n"
            .getBytes(StandardCharsets.US_ASCII);

    assertThatThrownBy(() -> PemKeys.privateKey(pem))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("no unencrypted PKCS#8 key (BEGIN PRIVATE KEY)");
  }

  @Test
  void readsTheCertificatesOfAChain() throws IOException {
    byte[] cert = resource("ssl/test.crt");
    byte[] chain = new byte[cert.length * 2];
    System.arraycopy(cert, 0, chain, 0, cert.length);
    System.arraycopy(cert, 0, chain, cert.length, cert.length);

    X509Certificate[] certificates = PemKeys.certificates(chain);

    assertThat(certificates).hasSize(2);
    assertThat(certificates[0].getSubjectX500Principal().getName()).isEqualTo("CN=localhost");
  }

  @Test
  void refusesDataWithoutACertificate() {
    byte[] pem =
        "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n"
            .getBytes(StandardCharsets.US_ASCII);

    assertThatThrownBy(() -> PemKeys.certificates(pem))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith("invalid certificate chain: ");
  }

  private static PrivateKey generate(String algorithm) throws Exception {
    return KeyPairGenerator.getInstance(algorithm).generateKeyPair().getPrivate();
  }

  private static byte[] pkcs8Pem(PrivateKey key) {
    return ("-----BEGIN PRIVATE KEY-----\n"
            + Base64.getMimeEncoder().encodeToString(key.getEncoded())
            + "\n-----END PRIVATE KEY-----\n")
        .getBytes(StandardCharsets.US_ASCII);
  }

  private static byte[] resource(String name) throws IOException {
    try (InputStream in = PemKeysTest.class.getClassLoader().getResourceAsStream(name)) {
      return in.readAllBytes();
    }
  }
}
