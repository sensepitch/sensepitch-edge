package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.InstanceOfAssertFactories.STRING;

import io.netty.buffer.ByteBufAllocator;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.util.ReferenceCountUtil;
import io.prometheus.metrics.model.registry.PrometheusRegistry;
import io.prometheus.metrics.model.snapshots.GaugeSnapshot;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/// The TLS policy, the SNI selection, the takeover of unchanged contexts and the certificate log
/// of [SslSetup].
/// [SslSetupIT] checks different key algorithms with OpenSSL. [ConfigReloadTest] covers reloads.
///
/// @author Jens Wilke
class SslSetupTest {

  // TLS policy

  /// The cipher suites the rule [SslSetup#CIPHER_SUITES] selects from what the TLS library
  /// supports, in the order of preference. A library upgrade that adds or drops a suite fails
  /// this test on purpose: review the suite against the policy in
  /// `doc/design/encrypted-transport.md`, then update this list and the document. A plain rule
  /// would, e.g., also have let `TLS_ECDHE_PSK_WITH_CHACHA20_POLY1305_SHA256` through.
  static final List<String> KNOWN_CIPHER_SUITES =
      List.of(
          "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256",
          "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256",
          "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384",
          "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384",
          "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256",
          "TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256",
          "TLS_AES_128_GCM_SHA256",
          "TLS_AES_256_GCM_SHA384",
          "TLS_CHACHA20_POLY1305_SHA256");

  @Test
  void enabledCipherSuitesAreKnown() {
    SSLEngine engine = testContext().newEngine(ByteBufAllocator.DEFAULT);
    try {
      assertThat(engine.getEnabledCipherSuites()).containsExactlyElementsOf(KNOWN_CIPHER_SUITES);
    } finally {
      ReferenceCountUtil.release(engine);
    }
  }

  /// The test certificate is RSA, the ECDSA suites are covered by [#enabledCipherSuitesAreKnown]
  @ParameterizedTest
  @CsvSource({
    "TLSv1.3, TLS_AES_128_GCM_SHA256",
    "TLSv1.2, TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256",
    "TLSv1.2, TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384",
    "TLSv1.2, TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256"
  })
  void acceptedHandshakes(String protocol, String cipherSuite) {
    SslContext client = client(protocol, List.of(cipherSuite));
    assertThatCode(() -> SslContextCheck.requireHandshake(testContext(), client, MAX_ROUNDTRIPS))
        .doesNotThrowAnyException();
  }

  /// Old protocols, and TLS 1.2 without forward secrecy or with CBC. The client offers only the
  /// rejected protocol or suite, so nothing else can fail the handshake; the reason is the alert
  /// the server sends, as the client reports it.
  @ParameterizedTest
  @CsvSource({
    "TLSv1.1, TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA, TLSV1_ALERT_PROTOCOL_VERSION",
    "TLSv1, TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA, TLSV1_ALERT_PROTOCOL_VERSION",
    "TLSv1.2, TLS_RSA_WITH_AES_128_GCM_SHA256, SSLV3_ALERT_HANDSHAKE_FAILURE",
    "TLSv1.2, TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA, SSLV3_ALERT_HANDSHAKE_FAILURE"
  })
  void rejectedHandshakes(String protocol, String cipherSuite, String reason) {
    SslContext client = client(protocol, List.of(cipherSuite));
    assertThatThrownBy(
            () -> SslContextCheck.requireHandshake(testContext(), client, MAX_ROUNDTRIPS))
        .isInstanceOf(SSLException.class)
        .hasMessageContaining(reason);
  }

  /// Netty lists `SSLv2Hello` among the enabled protocols of every OpenSSL engine and offers no
  /// way to remove it, so the test checks what the server answers to such a hello. BoringSSL reads
  /// the SSL 2.0 format, but it carries no extensions, so no ECDHE group can be agreed and the
  /// cipher policy leaves no suite: the server answers with a fatal `handshake_failure` alert, as
  /// to a TLS 1.2 hello without extensions.
  @Test
  void sslV2HelloIsRejected() throws SSLException {
    byte[] hello =
        new ClientHelloBuilder()
            .legacyVersion(TLS_1_2_VERSION)
            .ciphers(TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256)
            .sslV2Hello();
    SSLEngine engine = testContext().newEngine(ByteBufAllocator.DEFAULT);
    try {
      engine.unwrap(ByteBuffer.wrap(hello), ByteBuffer.allocate(APPLICATION_BUFFER));
      Runnable task;
      while ((task = engine.getDelegatedTask()) != null) {
        task.run();
      }
      ByteBuffer answer = ByteBuffer.allocate(engine.getSession().getPacketBufferSize());
      engine.wrap(ByteBuffer.allocate(0), answer);
      answer.flip();
      assertThat(answer.remaining()).isEqualTo(ALERT_RECORD_LENGTH);
      assertThat(answer.get(0)).isEqualTo(ALERT_CONTENT_TYPE);
      assertThat(answer.get(ALERT_RECORD_LENGTH - 2)).isEqualTo(FATAL);
      assertThat(answer.get(ALERT_RECORD_LENGTH - 1)).isEqualTo(HANDSHAKE_FAILURE);
    } finally {
      ReferenceCountUtil.release(engine);
    }
  }

  /// Roundtrips of the in-memory handshakes, the production limit of [SslContextCheck]
  private static final int MAX_ROUNDTRIPS = 10;

  private static final int TLS_1_2_VERSION = 0x0303;

  private static final int TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256 = 0xc02f;

  /// Room for what the engine decodes, nothing in these tests
  private static final int APPLICATION_BUFFER = 16 * 1024;

  /// A TLS alert record: a five byte record header, then level and description (RFC 5246, 7.2)
  private static final int ALERT_RECORD_LENGTH = 7;

  private static final byte ALERT_CONTENT_TYPE = 21;

  private static final byte FATAL = 2;

  private static final byte HANDSHAKE_FAILURE = 40;

  /// The server context of the test certificate, as the client-facing listener builds it
  private static SslContext testContext() {
    return build(ListenConfig.builder().ssl(ConfigReloadTest.TEST_SSL).build()).map(null);
  }

  /// An OpenSSL client that offers only the given protocol and suites and trusts any certificate
  private static SslContext client(String protocol, List<String> cipherSuites) {
    try {
      return SslContextBuilder.forClient()
          .sslProvider(SslProvider.OPENSSL)
          .trustManager(InsecureTrustManagerFactory.INSTANCE)
          .protocols(protocol)
          .ciphers(cipherSuites)
          .build();
    } catch (SSLException e) {
      throw new IllegalStateException(e);
    }
  }

  // SNI selection

  /// A certificate of its own per entry, an equal [SslConfig] shares its context
  @Test
  void exactSniOverridesWildcardAndMissesUseDefault() {
    SslConfig wildcardSsl =
        SslConfig.builder()
            .certPath("classpath:ssl/wildcard.crt")
            .keyPath("classpath:ssl/test.key")
            .build();
    SslSetup setup =
        build(
            ListenConfig.builder()
                .ssl(ConfigReloadTest.TEST_SSL)
                .snis(
                    List.of(
                        new SniConfig("*.example.org", wildcardSsl),
                        new SniConfig("api.example.org", ConfigReloadTest.OTHER_SSL)))
                .build());
    var fallback = setup.map(null);
    var wildcard = setup.map("one.example.org");
    assertThat(wildcard).isNotSameAs(fallback).isSameAs(setup.map("TWO.example.org"));
    assertThat(setup.map("api.example.org")).isNotSameAs(wildcard).isNotSameAs(fallback);
    assertThat(setup.map("example.org")).isSameAs(fallback);
    assertThat(setup.map("-bad.example.org")).isSameAs(fallback);
    assertThat(setup.map("*.example.org")).isSameAs(fallback);
    assertThat(setup.map("two.one.example.org")).isSameAs(fallback);
  }

  // QUIC contexts

  /// The QUIC contexts follow the rules of the TLS contexts: a context per entry, the default on a
  /// miss
  @Test
  void quicContextsAreSelectedLikeTheTlsContexts() {
    SslConfig wildcardSsl =
        SslConfig.builder()
            .certPath("classpath:ssl/wildcard.crt")
            .keyPath("classpath:ssl/test.key")
            .build();
    SslSetup setup =
        SslSetup.build(
            ListenConfig.builder()
                .ssl(ConfigReloadTest.TEST_SSL)
                .snis(List.of(new SniConfig("*.example.org", wildcardSsl)))
                .build(),
            Set.of(),
            null,
            new ConfigFiles(),
            true);
    var fallback = setup.mapQuic(null);
    assertThat(fallback).isNotNull();
    assertThat(setup.mapQuic("one.example.org")).isNotNull().isNotSameAs(fallback);
    assertThat(setup.mapQuic("-bad.example.org")).isSameAs(fallback);
    assertThat(setup.mapQuic("example.com")).isSameAs(fallback);
  }

  @Test
  void quicContextOfASetupWithoutQuicIsRefused() {
    SslSetup setup = build(ListenConfig.builder().ssl(ConfigReloadTest.TEST_SSL).build());
    assertThatThrownBy(() -> setup.mapQuic(null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("QUIC is disabled");
  }

  /// A bundle without a QUIC context, shared from the class path or taken over from the previous
  /// setup, is loaded again for a setup with QUIC; a bundle with one serves both. The class path
  /// bundles are shared by the JVM and keyed by the configured location, so this test uses a
  /// spelling only this class uses, the Let's Encrypt tests of this class run in order with it.
  @Test
  void bundleWithoutQuicContextIsLoadedAgainForQuic() throws IOException {
    ListenConfig classPath =
        ListenConfig.builder()
            .ssl(
                SslConfig.builder()
                    .certPath("classpath:/letsencrypt/live/example.org/fullchain.pem")
                    .keyPath("classpath:/letsencrypt/live/example.org/privkey.pem")
                    .build())
            .build();
    SslSetup withoutQuic = build(classPath);
    SslSetup withQuic = SslSetup.build(classPath, Set.of(), null, new ConfigFiles(), true);
    assertThat(withQuic.map(null)).isNotSameAs(withoutQuic.map(null));
    assertThat(build(classPath).map(null)).isSameAs(withQuic.map(null));
    SslFiles ssl = copyKeyAndCertificate();
    SslSetup first = build(ssl.listen());
    SslSetup next = SslSetup.build(ssl.listen(), Set.of(), first, new ConfigFiles(), true);
    assertThat(next.map(null)).isNotSameAs(first.map(null));
    assertThat(next.mapQuic(null)).isNotNull();
  }

  @Test
  void wildcardLetsEncryptUsesSuffixDirectory() {
    var listen =
        ListenConfig.builder()
            .letsEncrypt(true)
            .letsEncryptPrefix("classpath:/letsencrypt/live/")
            .ssl(ConfigReloadTest.TEST_SSL)
            .build();
    var setup = SslSetup.build(listen, Set.of("*.example.org"), null, new ConfigFiles());
    assertThat(setup.map("tenant.example.org")).isNotSameAs(setup.map("example.org"));
  }

  @Test
  void missingHosts() {
    ListenConfig listenConfig =
        ListenConfig.builder()
            .letsEncrypt(true)
            .letsEncryptPrefix("classpath:/letsencrypt/live/")
            .build();
    assertThatThrownBy(() -> build(listenConfig))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("SSL setup missing");
  }

  @Test
  void missingSetup() {
    ListenConfig listenConfig = ListenConfig.builder().hosts(List.of("example.org")).build();
    assertThatThrownBy(() -> build(listenConfig))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("SSL setup missing");
  }

  /// Without a default, the first SNI context is the default
  @Test
  void sniSetup() {
    ListenConfig listenConfig =
        ListenConfig.builder()
            .hosts(List.of("example.org"))
            .snis(
                List.of(
                    SniConfig.builder().host("example.org").ssl(ConfigReloadTest.TEST_SSL).build()))
            .build();
    var setup = build(listenConfig);
    assertThat(setup.map("example.org")).isNotNull().isSameAs(setup.map(null));
  }

  @Test
  void letsEncrypt() {
    ListenConfig listenConfig =
        ListenConfig.builder()
            .hosts(List.of("example.org"))
            .letsEncrypt(true)
            .letsEncryptPrefix("classpath:/letsencrypt/live/")
            .build();
    assertThat(build(listenConfig).map("example.org")).isNotNull();
  }

  @Test
  void missingKey() {
    SslConfig cfg =
        SslConfig.builder().certPath("classpath:ssl/test.crt").keyPath("classpath:nope").build();
    assertThatThrownBy(() -> build(ListenConfig.builder().ssl(cfg).build()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Cannot read classpath:nope")
        .hasCauseInstanceOf(FileNotFoundException.class);
  }

  /// Writes a newly generated private key as PKCS#8 PEM, the format of `ssl/test.key`, for a key
  /// that belongs to no certificate
  static Path writeNewKey(String algorithm, Path dir) throws IOException, NoSuchAlgorithmException {
    byte[] encoded =
        KeyPairGenerator.getInstance(algorithm).generateKeyPair().getPrivate().getEncoded();
    String pem =
        "-----BEGIN PRIVATE KEY-----\n"
            + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                .encodeToString(encoded)
            + "\n-----END PRIVATE KEY-----\n";
    return Files.writeString(dir.resolve(algorithm.toLowerCase(Locale.ROOT) + ".key"), pem);
  }

  // takeover of unchanged contexts

  @TempDir Path dir;

  @Test
  void equalConfigInOneBuildSharesTheContext() {
    SslSetup setup =
        build(
            ListenConfig.builder()
                .ssl(ConfigReloadTest.TEST_SSL)
                .snis(
                    List.of(new SniConfig("a.com", ConfigReloadTest.TEST_SSL.toBuilder().build())))
                .build());
    assertThat(setup.map("a.com")).isSameAs(setup.map(null));
  }

  /// A class path certificate cannot change, its bundle is shared by all builds of the JVM, also
  /// without a previous setup
  @Test
  void classPathBundleIsSharedAcrossBuilds() {
    ListenConfig listen = ListenConfig.builder().ssl(ConfigReloadTest.TEST_SSL).build();
    assertThat(build(listen).map(null)).isSameAs(build(listen).map(null));
  }

  /// A file can change, its bundle is only taken over from the previous setup, never shared;
  /// also when only the key is a file
  @Test
  void fileBundleIsNotSharedWithoutPrevious() throws IOException {
    SslFiles ssl = copyKeyAndCertificate();
    assertThat(build(ssl.listen()).map(null)).isNotSameAs(build(ssl.listen()).map(null));
    ListenConfig fileKey =
        ListenConfig.builder()
            .ssl(ConfigReloadTest.TEST_SSL.toBuilder().keyPath(ssl.key().toString()).build())
            .build();
    assertThat(build(fileKey).map(null)).isNotSameAs(build(fileKey).map(null));
  }

  /// The files of a context taken over are recorded in the next build, so the watcher keeps
  /// watching them
  @Test
  void unchangedContextIsTakenOver() throws IOException {
    SslFiles ssl = copyKeyAndCertificate();
    SslSetup first = build(ssl.listen());
    ConfigFiles files = new ConfigFiles();
    SslSetup next = SslSetup.build(ssl.listen(), Set.of(), first, files);
    assertThat(next.map(null)).isSameAs(first.map(null));
    assertThat(files.snapshot().files()).containsKeys(ssl.cert(), ssl.key());
  }

  /// A renewed certificate, replaced by a rename like Kubernetes and certbot do
  @Test
  void changedFileIsLoadedAgain() throws IOException {
    SslFiles ssl = copyKeyAndCertificate();
    SslSetup first = build(ssl.listen());
    Path renewed = copy("ssl/test.crt", dir.resolve("renewed.crt"));
    Files.move(
        renewed, ssl.cert(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    SslSetup next = SslSetup.build(ssl.listen(), Set.of(), first, new ConfigFiles());
    assertThat(next.map(null)).isNotSameAs(first.map(null));
  }

  /// A missing key is recorded in the build's files, so the reload is tried again when it appears
  @Test
  void missingFileIsRecorded() throws IOException {
    SslFiles ssl = copyKeyAndCertificate();
    Files.delete(ssl.key());
    ConfigFiles files = new ConfigFiles();
    assertThatThrownBy(() -> SslSetup.build(ssl.listen(), Set.of(), null, files))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(files.snapshot().files())
        .containsEntry(ssl.key(), ConfigFiles.Fingerprint.ABSENT)
        .containsKey(ssl.cert());
  }

  // known hosts without a certificate

  @RegisterExtension LogCapture logs = new LogCapture();

  /// A known host without its Let's Encrypt files gets the default context, is counted and warned
  /// about with the missing file, which is recorded, so the watcher reloads when it appears
  @Test
  void knownHostWithoutFilesGetsTheDefault() throws IOException {
    copyLetsEncrypt("a.org");
    ListenConfig listen = letsEncryptIn(ConfigReloadTest.TEST_SSL, "a.org", "b.org");
    ConfigFiles files = new ConfigFiles();
    SslSetup setup = SslSetup.build(listen, Set.of(), null, files);
    assertThat(setup.map("b.org")).isSameAs(setup.map(null));
    assertThat(setup.map("a.org")).isNotSameAs(setup.map(null));
    assertThat(setup.hostsWithoutCertificate()).containsExactly("b.org");
    Path missing = dir.resolve("b.org/fullchain.pem");
    assertThat(files.snapshot().files()).containsEntry(missing, ConfigFiles.Fingerprint.ABSENT);
    assertThat(logs.entries())
        .filteredOn(e -> e.info().level() == System.Logger.Level.WARNING)
        .extracting(LogCapture.Entry::message)
        .containsExactly(
            "No certificate for known host b.org, it gets the default certificate until its files"
                + " appear, missing: "
                + missing);
    assertThat(setup.certificateList()).doesNotContain("b.org");
  }

  /// The certificate is there, the key is not written yet: the host has no certificate either,
  /// the warning names the key
  @Test
  void missingKeyOfAKnownHost() throws IOException {
    Files.delete(copyLetsEncrypt("a.org").resolve("privkey.pem"));
    SslSetup setup = build(letsEncryptIn(ConfigReloadTest.TEST_SSL, "a.org"));
    assertThat(setup.map("a.org")).isSameAs(setup.map(null));
    assertThat(setup.hostsWithoutCertificate()).containsExactly("a.org");
    assertThat(logs.messages(SslSetup.class))
        .singleElement(STRING)
        .endsWith("missing: " + dir.resolve("a.org/privkey.pem"));
  }

  /// Without `listen.ssl` the first loaded host is the default, also for a host without files;
  /// without any loaded host the setup is missing, as before
  @Test
  void withoutDefaultTheFirstLoadedHostAnswers() throws IOException {
    ListenConfig onlyMissing = letsEncryptIn(null, "b.org");
    assertThatThrownBy(() -> build(onlyMissing))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("SSL setup missing");
    copyLetsEncrypt("a.org");
    SslSetup setup = build(letsEncryptIn(null, "a.org", "b.org"));
    assertThat(setup.map("b.org")).isSameAs(setup.map("a.org")).isSameAs(setup.map(null));
    assertThat(setup.hostsWithoutCertificate()).containsExactly("b.org");
  }

  /// Only absence is accepted: a certificate that exists but is broken is refused, as before
  @Test
  void brokenFileOfAKnownHostIsRefused() throws IOException {
    Path cert = copyLetsEncrypt("a.org").resolve("fullchain.pem");
    Files.writeString(cert, "-----BEGIN CERTIFICATE-----\nhalf written");
    ListenConfig listen = letsEncryptIn(ConfigReloadTest.TEST_SSL, "a.org");
    assertThatThrownBy(() -> build(listen))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Invalid certificate: " + cert);
  }

  /// A host whose files were deleted since the last build is dropped: it is not taken over
  @Test
  void hostWhoseFilesWereDeletedIsDropped() throws IOException {
    Path host = copyLetsEncrypt("a.org");
    ListenConfig listen = letsEncryptIn(ConfigReloadTest.TEST_SSL, "a.org");
    SslSetup first = build(listen);
    assertThat(first.hostsWithoutCertificate()).isEmpty();
    Files.delete(host.resolve("fullchain.pem"));
    SslSetup next = SslSetup.build(listen, Set.of(), first, new ConfigFiles());
    assertThat(next.map("a.org")).isSameAs(next.map(null)).isNotSameAs(first.map("a.org"));
    assertThat(next.hostsWithoutCertificate()).containsExactly("a.org");
    assertThat(next.certificateChanges(first)).startsWith("\n  removed a.org: ");
  }

  /// An SNI entry gives a host without Let's Encrypt files its certificate, it is not counted;
  /// a missing file of an SNI entry is still refused
  @Test
  void sniEntryOfAHostWithoutFiles() throws IOException {
    ListenConfig listen =
        letsEncryptIn(ConfigReloadTest.TEST_SSL, "a.org").toBuilder()
            .snis(List.of(new SniConfig("a.org", ConfigReloadTest.OTHER_SSL)))
            .build();
    SslSetup setup = build(listen);
    assertThat(setup.map("a.org")).isNotSameAs(setup.map(null));
    assertThat(setup.hostsWithoutCertificate()).isEmpty();
    assertThat(logs.messages(SslSetup.class)).isEmpty();
    SslConfig missing =
        SslConfig.builder()
            .certPath(dir.resolve("sni/fullchain.pem").toString())
            .keyPath(dir.resolve("sni/privkey.pem").toString())
            .build();
    ListenConfig missingSni =
        listen.toBuilder().snis(List.of(new SniConfig("a.org", missing))).build();
    assertThatThrownBy(() -> build(missingSni))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Cannot read " + missing.certPath())
        .hasCauseInstanceOf(NoSuchFileException.class);
  }

  /// The gauge reads the supplied setup at every scrape
  @Test
  void gaugeCountsTheHostsWithoutCertificate() throws IOException {
    copyLetsEncrypt("a.org");
    AtomicReference<SslSetup> active =
        new AtomicReference<>(build(letsEncryptIn(ConfigReloadTest.TEST_SSL, "a.org", "b.org")));
    PrometheusRegistry registry = new PrometheusRegistry();
    SslSetup.metrics(active::get).registerCollectors(registry::register);
    assertThat(hostsWithoutCertificate(registry)).isEqualTo(1);
    active.set(build(letsEncryptIn(ConfigReloadTest.TEST_SSL, "a.org")));
    assertThat(hostsWithoutCertificate(registry)).isZero();
  }

  /// The value of the gauge `sensepitch_tls_hosts_without_certificate`
  static double hostsWithoutCertificate(PrometheusRegistry registry) {
    return ((GaugeSnapshot)
            registry.scrape().stream()
                .filter(
                    s ->
                        s.getMetadata()
                            .getPrometheusName()
                            .equals(SslSetup.HOSTS_WITHOUT_CERTIFICATE_METRIC))
                .findFirst()
                .orElseThrow())
        .getDataPoints()
        .getFirst()
        .getValue();
  }

  /// Let's Encrypt in the temporary directory for the hosts, with an optional default
  private ListenConfig letsEncryptIn(SslConfig defaultSsl, String... hosts) {
    return ListenConfig.builder()
        .letsEncrypt(true)
        .letsEncryptPrefix(dir + "/")
        .hosts(List.of(hosts))
        .ssl(defaultSsl)
        .build();
  }

  /// Copies the test certificate of `example.org` into the host's Let's Encrypt directory
  private Path copyLetsEncrypt(String host) throws IOException {
    Path hostDir = Files.createDirectories(dir.resolve(host));
    copy("letsencrypt/live/example.org/fullchain.pem", hostDir.resolve("fullchain.pem"));
    copy("letsencrypt/live/example.org/privkey.pem", hostDir.resolve("privkey.pem"));
    return hostDir;
  }

  // certificate log

  @Test
  void changes() {
    Map<String, String> previous = Map.of("a.com", "A1", "b.com", "B", "c.com", "C");
    Map<String, String> current = Map.of("a.com", "A2", "b.com", "B", "d.com", "D");
    assertThat(SslSetup.changes(previous, current))
        .isEqualTo(
            "\n  changed a.com: A2"
                + "\n    was: A1"
                + "\n  removed c.com: C"
                + "\n  added d.com: D");
    assertThat(SslSetup.changes(previous, previous)).isEmpty();
  }

  /// The hosts sorted, the default under its pseudo host among them
  @Test
  void list() {
    Map<String, String> descriptionsByHost =
        Map.of("e.com", "E", SslSetup.DEFAULT_HOST, "D", "a.com", "A");
    assertThat(SslSetup.list(descriptionsByHost))
        .isEqualTo("\n  a.com: A\n  default_host: D\n  e.com: E");
  }

  @Test
  void invalidCertificateIsRejected() throws IOException {
    SslFiles ssl = copyKeyAndCertificate();
    Files.writeString(ssl.cert(), "-----BEGIN CERTIFICATE-----\nhalf written");
    ConfigFiles files = new ConfigFiles();
    assertThatThrownBy(() -> SslSetup.build(ssl.listen(), Set.of(), null, files))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Invalid certificate: " + ssl.cert());
    assertThat(files.snapshot().files()).containsKeys(ssl.cert(), ssl.key());
  }

  private static SslSetup build(ListenConfig listen) {
    return SslSetup.build(listen, Set.of(), null, new ConfigFiles());
  }

  /// Key and certificate as files in the temporary directory, class path resources are not
  /// recorded
  record SslFiles(Path cert, Path key) {

    ListenConfig listen() {
      return ListenConfig.builder()
          .ssl(SslConfig.builder().certPath(cert.toString()).keyPath(key.toString()).build())
          .build();
    }
  }

  private SslFiles copyKeyAndCertificate() throws IOException {
    return new SslFiles(
        copy("ssl/test.crt", dir.resolve("test.crt")),
        copy("ssl/test.key", dir.resolve("test.key")));
  }

  private static Path copy(String resource, Path target) throws IOException {
    try (InputStream in = SslSetupTest.class.getResourceAsStream("/" + resource)) {
      Files.copy(in, target);
    }
    return target;
  }
}
