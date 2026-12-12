package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.sensepitch.edge.TestingParameters.EVENT_TIMEOUT;
import static org.sensepitch.edge.TestingParameters.EVENT_TIMEOUT_SECONDS;
import static org.sensepitch.edge.TestingParameters.OUT_OF_REACH_MILLIS;
import static org.sensepitch.edge.TestingParameters.TEST_TIMEOUT_SECONDS;
import static org.sensepitch.edge.TestingParameters.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.netty.handler.codec.http3.Http3;
import io.netty.handler.codec.quic.QuicChannel;
import io.netty.handler.codec.quic.QuicSslContextBuilder;
import io.netty.handler.codec.quic.QuicStreamChannel;
import io.prometheus.metrics.model.snapshots.CounterSnapshot;
import io.prometheus.metrics.model.snapshots.MetricSnapshot;
import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/// The HTTP/3 listener over real UDP on loopback, with the Netty client [Http3TestClient]: the
/// request pipeline on a stream, the certificate by server name and its reload, the handshake
/// gauge and limits, the graceful shutdown with GOAWAY, and `Alt-Svc` on the TLS listener. The
/// parts that need no QUIC connection are unit tested: the configuration in [ListenConfigTest],
/// the keys in [PemKeysTest], the QUIC contexts in [SslSetupTest], the request normalization in
/// [Http3RequestNormalizerTest].
///
/// A pending handshake is held by a relay that passes only the client's first packet to the
/// edge, so the handshake cannot complete while the test looks at it.
///
/// @author Jens Wilke
@Timeout(TEST_TIMEOUT_SECONDS)
class QuicListenerIT {

  private static final String HOST = "example.com";
  private static final String WILDCARD_HOST = "www.example.org";
  private static final String RESPONSE_BODY = "hello over h3";
  private static final String SLOW_PATH = "/slow";
  private static final String DEFAULT_SUBJECT = "CN=localhost";
  private static final String WILDCARD_SUBJECT = "CN=*.example.org";
  private static final String HANDSHAKES = "sensepitch_quic_handshakes";
  private static final String HANDSHAKES_PENDING = "sensepitch_quic_handshakes_pending";
  private static final String COUNTRY_HEADER =
      IpTraitsHandler.COUNTRY_HEADER.toLowerCase(Locale.ROOT);

  /// Clients with a port of their own each, so the kernel spreads them over the sockets
  private static final int CLIENTS = 8;

  /// HTTP/3 error code of a request the client cancelled, RFC 9114 section 8.1
  private static final int H3_REQUEST_CANCELLED = 0x10c;

  /// The largest QUIC datagram the relay passes on, RFC 9000 section 14 allows up to 65527 bytes
  private static final int MAX_DATAGRAM = 65_527;

  private final BlockingQueue<Map<String, String>> upstreamHeaders = new LinkedBlockingQueue<>();
  private final BlockingQueue<String> upstreamBodies = new LinkedBlockingQueue<>();
  private final CountDownLatch slowArrived = new CountDownLatch(1);
  private final CountDownLatch releaseSlow = new CountDownLatch(1);
  private final RequestLogCapture requestLog = new RequestLogCapture();

  @TempDir private Path directory;

  private Proxy proxy;
  private ProxyConfig config;
  private RequestLogConfig requestLogConfig = RequestLogConfig.builder().plainText(true).build();
  private HttpServer upstream;
  private int port;

  @AfterEach
  void stop() throws Exception {
    releaseSlow.countDown();
    if (proxy != null) {
      proxy.shutdown();
    }
    TestingParameters.stop(upstream);
  }

  // the request pipeline on a stream

  @Test
  void requestsPassTheRequestPipelineToTheUpstream() throws Exception {
    start(UnaryOperator.identity(), UnaryOperator.identity());
    try (Http3TestClient client = new Http3TestClient()) {
      QuicChannel connection = client.connect(quicAddress(), HOST);

      Http3TestClient.Response response = Http3TestClient.get(connection, HOST, "/hello");

      assertThat(response.status()).isEqualTo(200);
      assertThat(response.body()).isEqualTo(RESPONSE_BODY);
      assertThat(response.headers().contains(AltSvcHandler.ALT_SVC)).isFalse();
      assertThat(takeUpstreamHeaders())
          .containsEntry("x-forwarded-for", Loopback.ADDRESS)
          .containsEntry("host", HOST)
          .containsEntry(COUNTRY_HEADER, "DE")
          .doesNotContainKey("transfer-encoding")
          .doesNotContainKey("x-http3-stream-id")
          .doesNotContainKey("x-http3-scheme");
      requestLog.awaitLine("first request is logged", line -> line.contains("/hello"));

      Http3TestClient.get(connection, HOST, "/again");

      assertThat(takeUpstreamHeaders()).containsEntry(COUNTRY_HEADER, "DE");
      requestLog.awaitLine("second request is logged", line -> line.contains("/again"));
      List<String> lines = requestLog.lines();
      assertThat(lines.get(0))
          .contains("HTTP/3.0 200")
          .contains(" " + Loopback.ADDRESS + " ")
          .contains("\"config-ip-match\"");
      String connectionId = lines.get(0).split(" ")[1].split("/")[0];
      assertThat(lines.get(0)).contains(" " + connectionId + "/0 ");
      assertThat(lines.get(1)).contains(" " + connectionId + "/1 ");
    }
  }

  /// One socket per event loop on the same port: the clients are spread by the kernel, every one
  /// is served by the codec of its connection
  @Test
  void clientsAreServedByTheSocketsOfAllEventLoops() throws Exception {
    start(UnaryOperator.identity(), UnaryOperator.identity());
    assertThat(proxy.quicListener().sockets())
        .isEqualTo(proxy.environment().eventLoopThreads())
        .isGreaterThan(1);
    for (int i = 0; i < CLIENTS; i++) {
      try (Http3TestClient client = new Http3TestClient()) {
        QuicChannel connection = client.connect(quicAddress(), HOST);
        assertThat(Http3TestClient.get(connection, HOST, "/client" + i).status()).isEqualTo(200);
        assertThat(Http3TestClient.get(connection, HOST, "/again" + i).status()).isEqualTo(200);
      }
    }
  }

  @Test
  void requestBodyWithoutLengthReachesTheUpstream() throws Exception {
    start(UnaryOperator.identity(), UnaryOperator.identity());
    try (Http3TestClient client = new Http3TestClient()) {
      QuicChannel connection = client.connect(quicAddress(), HOST);

      Http3TestClient.Response response =
          Http3TestClient.send(connection, "POST", HOST, "/upload", "payload")
              .get(EVENT_TIMEOUT_SECONDS, TimeUnit.SECONDS);

      assertThat(response.status()).isEqualTo(200);
      assertThat(takeUpstreamHeaders()).containsEntry("transfer-encoding", "chunked");
      assertThat(upstreamBodies.poll(EVENT_TIMEOUT_SECONDS, TimeUnit.SECONDS)).isEqualTo("payload");
    }
  }

  // protocol errors

  /// Netty ends the connection with `H3_EXCESSIVE_LOAD`; the edge counts it, there is no request
  @Test
  void headerSectionAboveTheLimitIsCounted() throws Exception {
    start(UnaryOperator.identity(), UnaryOperator.identity());
    try (Http3TestClient client = new Http3TestClient()) {
      QuicChannel connection = client.connect(quicAddress(), HOST);
      String path = "/" + "x".repeat(ConnectionConfig.DEFAULT.maxHeaderSize() * 2);

      Http3TestClient.send(connection, "GET", HOST, path, null);

      await("protocol error is counted", () -> ingressErrors("requesting", "http3") >= 1);
      assertThat(connection.closeFuture().await(EVENT_TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
    }
  }

  /// A browser cancels a request by resetting its stream, the QUIC form of a connection reset
  @Test
  void cancelledRequestIsCountedAsReset() throws Exception {
    start(UnaryOperator.identity(), UnaryOperator.identity());
    try (Http3TestClient client = new Http3TestClient()) {
      QuicChannel connection = client.connect(quicAddress(), HOST);
      QuicStreamChannel stream = Http3TestClient.sendHead(connection, "POST", HOST, "/upload", 10);
      await("request head reached the edge", () -> ingressRequestsStarted() >= 1);

      stream.shutdownOutput(H3_REQUEST_CANCELLED);

      await("reset is counted", () -> ingressErrors("upload", "reset") >= 1);
    }
  }

  // Alt-Svc on the TLS listener

  @Test
  void tlsListenerAnnouncesTheAdvertisedPort() throws Exception {
    start(quic -> quic.advertisedPort(443), UnaryOperator.identity());

    String response = tlsRequest();

    assertThat(response).contains("alt-svc: h3=\":443\"; ma=" + AltSvcHandler.MAX_AGE_SECONDS);
  }

  @Test
  void disabledBindsNoUdpPortAndAnnouncesNothing() throws Exception {
    start(quic -> quic.enable(false), UnaryOperator.identity());

    String response = tlsRequest();

    assertThat(proxy.quicListener()).isNull();
    assertThat(response).startsWith("http/1.1 200").doesNotContain("alt-svc");
    try (DatagramSocket socket = new DatagramSocket(quicAddress())) {
      assertThat(socket.isBound()).isTrue();
    }
  }

  // certificates

  @Test
  void certificateIsSelectedByServerName() throws Exception {
    start(UnaryOperator.identity(), UnaryOperator.identity());
    try (Http3TestClient client = new Http3TestClient()) {
      assertThat(subject(client.connect(quicAddress(), WILDCARD_HOST))).isEqualTo(WILDCARD_SUBJECT);
      assertThat(subject(client.connect(quicAddress(), HOST))).isEqualTo(DEFAULT_SUBJECT);
      QuicChannel withoutServerName = client.connect(quicAddress(), null);
      assertThat(Http3TestClient.get(withoutServerName, HOST, "/").status()).isEqualTo(200);
      assertThat(subject(withoutServerName)).isEqualTo(DEFAULT_SUBJECT);
    }
  }

  @Test
  void reloadedCertificateServesTheNextHandshake() throws Exception {
    Path cert = directory.resolve("cert.pem");
    Path key = directory.resolve("key.pem");
    copyResource("ssl/test.crt", cert);
    copyResource("ssl/test.key", key);
    start(
        UnaryOperator.identity(),
        listen ->
            listen.ssl(
                SslConfig.builder().certPath(cert.toString()).keyPath(key.toString()).build()));
    try (Http3TestClient client = new Http3TestClient()) {
      assertThat(subject(client.connect(quicAddress(), HOST))).isEqualTo(DEFAULT_SUBJECT);
      copyResource("ssl/wildcard.crt", cert);

      assertThat(proxy.reload(config)).isEqualTo(ReloadResult.APPLIED);

      assertThat(subject(client.connect(quicAddress(), HOST))).isEqualTo(WILDCARD_SUBJECT);
    }
  }

  // handshakes

  @Test
  void failedHandshakeIsCountedAndLeavesNothingPending() throws Exception {
    start(UnaryOperator.identity(), UnaryOperator.identity());
    // the default trust does not know the self-signed test certificate
    try (Http3TestClient verifying =
        new Http3TestClient(
            QuicSslContextBuilder.forClient()
                .applicationProtocols(Http3.supportedApplicationProtocols())
                .build())) {
      assertThatThrownBy(() -> verifying.connect(quicAddress(), HOST)).isNotNull();

      await("failed handshake is counted", () -> handshakes("failed") >= 1);
      assertThat(pendingHandshakes()).isZero();
      assertThat(handshakes("completed")).isZero();
    }
  }

  @Test
  void handshakeAboveThePendingLimitIsRejected() throws Exception {
    start(
        quic -> quic.maxPendingHandshakes(1).handshakeTimeoutSeconds(OUT_OF_REACH_MILLIS / 1000),
        UnaryOperator.identity());
    try (DatagramSocket relay = relay();
        Http3TestClient held = new Http3TestClient();
        Http3TestClient second = new Http3TestClient()) {
      holdHandshake(relay, held);
      await("held handshake is pending", () -> pendingHandshakes() == 1);

      second.connectAsync(quicAddress(), HOST);

      await("handshake above the limit is rejected", () -> handshakes("rejected_limit") >= 1);
      assertThat(pendingHandshakes()).isEqualTo(1);
    }
  }

  @Test
  void handshakeNotCompleteInTimeIsClosed() throws Exception {
    start(quic -> quic.handshakeTimeoutSeconds(1), UnaryOperator.identity());
    try (DatagramSocket relay = relay();
        Http3TestClient held = new Http3TestClient()) {
      holdHandshake(relay, held);

      await("handshake times out", () -> handshakes("timeout") >= 1);
      assertThat(pendingHandshakes()).isZero();
    }
  }

  // connection migration

  /// A NAT rebinding: the client's packets come from another address after the first request.
  /// QUIC validates the new path, then the requests carry the new address, upstream and in the
  /// request log; the IP traits are looked up for it.
  @Test
  void migratedClientIsSeenWithItsNewAddressOnceValidated() throws Exception {
    requestLogConfig = RequestLogConfig.builder().build();
    start(UnaryOperator.identity(), UnaryOperator.identity());
    try (MigratingRelay relay = new MigratingRelay(quicAddress());
        Http3TestClient client = new Http3TestClient()) {
      QuicChannel connection = client.connect(relay.address(), HOST);
      assertThat(Http3TestClient.get(connection, HOST, "/before").status()).isEqualTo(200);
      assertThat(takeUpstreamHeaders()).containsEntry("x-forwarded-for", Loopback.ADDRESS);

      relay.migrate();

      await(
          "a request carries the new address",
          () -> {
            Http3TestClient.get(connection, HOST, "/after");
            return MigratingRelay.MIGRATED_ADDRESS.equals(
                takeUpstreamHeaders().get("x-forwarded-for"));
          });
      requestLog.awaitLine(
          "request from the new address is logged",
          line -> line.contains("\"client.address\":\"" + MigratingRelay.MIGRATED_ADDRESS));
      JsonNode record =
          new ObjectMapper()
              .readTree(
                  requestLog.lines().stream()
                      .filter(line -> line.contains(MigratingRelay.MIGRATED_ADDRESS))
                      .findFirst()
                      .orElseThrow());
      assertThat(record.get("server.port").asInt()).isEqualTo(port);
      assertThat(record.get("client.port").asInt()).isEqualTo(relay.migratedPort());
      assertThat(record.get("network.protocol.version").asText()).isEqualTo("3");
      assertThat(record.get("network.transport").asText()).isEqualTo("quic");
    }
  }

  // shutdown

  @Test
  void shutdownSendsGoAwayAndCompletesTheOpenRequest() throws Exception {
    start(UnaryOperator.identity(), UnaryOperator.identity());
    try (Http3TestClient client = new Http3TestClient();
        Http3TestClient late = new Http3TestClient()) {
      QuicChannel connection = client.connect(quicAddress(), HOST);
      CompletableFuture<Http3TestClient.Response> slow =
          Http3TestClient.send(connection, "GET", HOST, SLOW_PATH, null);
      assertThat(slowArrived.await(EVENT_TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
      CompletableFuture<Void> shutdown = CompletableFuture.runAsync(proxy::shutdown);

      assertThat(client.goAways.poll(EVENT_TIMEOUT_SECONDS, TimeUnit.SECONDS)).isNotNull();
      // Netty's HTTP/3 client sends no request after a GOAWAY, a plain QUIC stream does
      assertThat(Http3TestClient.resetCode(connection))
          .isEqualTo(QuicConnectionHandler.H3_REQUEST_REJECTED);
      assertThat(
              new ScrapedMetrics(proxy.metricsRegistry().scrape())
                  .counter("sensepitch_quic_streams_rejected")
                  .getValue())
          .isEqualTo(1);
      late.connectAsync(quicAddress(), HOST);
      await("connection during shutdown is rejected", () -> handshakes("rejected_shutdown") >= 1);
      assertThat(slow).isNotDone();
      releaseSlow.countDown();

      assertThat(slow.get(EVENT_TIMEOUT_SECONDS, TimeUnit.SECONDS).status()).isEqualTo(200);
      shutdown.get(EVENT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
      assertThat(connection.closeFuture().await(EVENT_TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
    }
  }

  // helpers

  private InetSocketAddress quicAddress() {
    return new InetSocketAddress(Loopback.ADDRESS, port);
  }

  private Map<String, String> takeUpstreamHeaders() throws InterruptedException {
    Map<String, String> headers = upstreamHeaders.poll(EVENT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    assertThat(headers).as("the upstream gets the request").isNotNull();
    return headers;
  }

  private static String subject(QuicChannel connection) throws Exception {
    String subject =
        Http3TestClient.serverCertificate(connection).getSubjectX500Principal().getName();
    connection.close().sync();
    return subject;
  }

  private static void copyResource(String resource, Path target) throws IOException {
    try (InputStream in = QuicListenerIT.class.getClassLoader().getResourceAsStream(resource)) {
      Files.write(target, in.readAllBytes());
    }
  }

  /// A UDP socket the client connects to instead of the edge, see [#holdHandshake]
  private static DatagramSocket relay() throws IOException {
    DatagramSocket relay = new DatagramSocket(0, InetAddress.getByName(Loopback.ADDRESS));
    relay.setSoTimeout((int) EVENT_TIMEOUT.toMillis());
    return relay;
  }

  /// Starts a handshake that cannot complete: only the client's first packet reaches the edge,
  /// from the relay, which drops the edge's answers
  private void holdHandshake(DatagramSocket relay, Http3TestClient client) throws IOException {
    client.connectAsync((InetSocketAddress) relay.getLocalSocketAddress(), HOST);
    DatagramPacket initial = new DatagramPacket(new byte[MAX_DATAGRAM], MAX_DATAGRAM);
    relay.receive(initial);
    relay.send(new DatagramPacket(initial.getData(), initial.getLength(), quicAddress()));
  }

  private double handshakes(String outcome) {
    MetricSnapshot snapshot =
        new ScrapedMetrics(proxy.metricsRegistry().scrape()).name2snapshot.get(HANDSHAKES);
    return snapshot == null
        ? 0
        : snapshot.getDataPoints().stream()
            .filter(point -> outcome.equals(point.getLabels().get("outcome")))
            .mapToDouble(point -> ((CounterSnapshot.CounterDataPointSnapshot) point).getValue())
            .sum();
  }

  private double ingressErrors(String phase, String type) {
    MetricSnapshot snapshot =
        new ScrapedMetrics(proxy.metricsRegistry().scrape())
            .name2snapshot.get("sensepitch_ingress_request_errors");
    return snapshot == null
        ? 0
        : snapshot.getDataPoints().stream()
            .filter(
                point ->
                    phase.equals(point.getLabels().get("phase"))
                        && type.equals(point.getLabels().get("type")))
            .mapToDouble(point -> ((CounterSnapshot.CounterDataPointSnapshot) point).getValue())
            .sum();
  }

  private double ingressRequestsStarted() {
    MetricSnapshot snapshot =
        new ScrapedMetrics(proxy.metricsRegistry().scrape())
            .name2snapshot.get("sensepitch_ingress_requests_started");
    return snapshot == null
        ? 0
        : snapshot.getDataPoints().stream()
            .mapToDouble(point -> ((CounterSnapshot.CounterDataPointSnapshot) point).getValue())
            .sum();
  }

  private double pendingHandshakes() {
    return new ScrapedMetrics(proxy.metricsRegistry().scrape())
        .gauge(HANDSHAKES_PENDING)
        .getValue();
  }

  /// A GET over the TLS listener, the response as lower case text
  private String tlsRequest() throws Exception {
    SSLContext context = SSLContext.getInstance("TLS");
    // the test certificate is self-signed, validation is deliberately skipped
    context.init(
        null,
        new TrustManager[] {
          new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {}

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {}

            @Override
            public X509Certificate[] getAcceptedIssuers() {
              return new X509Certificate[0];
            }
          }
        },
        new SecureRandom());
    try (SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket()) {
      socket.connect(quicAddress(), (int) EVENT_TIMEOUT.toMillis());
      socket.setSoTimeout((int) EVENT_TIMEOUT.toMillis());
      socket
          .getOutputStream()
          .write(
              ("GET / HTTP/1.1\r\nHost: " + HOST + "\r\nConnection: close\r\n\r\n")
                  .getBytes(StandardCharsets.US_ASCII));
      return new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII)
          .toLowerCase(Locale.ROOT);
    }
  }

  /// Starts an upstream and the proxy with QUIC enabled, and waits until it listens
  ///
  /// @param quic changes the QUIC configuration of the test
  /// @param listen changes the listen configuration of the test
  private void start(
      UnaryOperator<QuicConfig.Builder> quic, UnaryOperator<ListenConfig.Builder> listen)
      throws Exception {
    upstream = Loopback.httpServer();
    upstream.createContext(
        "/",
        exchange -> {
          Map<String, String> headers = new HashMap<>();
          exchange
              .getRequestHeaders()
              .forEach(
                  (name, values) -> headers.put(name.toLowerCase(Locale.ROOT), values.getFirst()));
          upstreamHeaders.add(headers);
          upstreamBodies.add(
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          if (exchange.getRequestURI().getPath().equals(SLOW_PATH)) {
            slowArrived.countDown();
            try {
              releaseSlow.await();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
          byte[] body = RESPONSE_BODY.getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    upstream.start();
    port = Loopback.freeTcpAndUdpPort();
    Path countryDatabase = directory.resolve("country.mmdb");
    TinyMmdb.writeGeoLite2Country(countryDatabase, "DE");
    ListenConfig.Builder listenBuilder =
        ListenConfig.builder()
            .ssl(
                SslConfig.builder()
                    .keyPath("classpath:ssl/test.key")
                    .certPath("classpath:ssl/test.crt")
                    .build())
            .snis(
                List.of(
                    new SniConfig(
                        "*.example.org",
                        SslConfig.builder()
                            .keyPath("classpath:ssl/test.key")
                            .certPath("classpath:ssl/wildcard.crt")
                            .build())))
            .address(Loopback.ADDRESS)
            .httpsPort(port)
            .connection(
                ConnectionConfig.DEFAULT.toBuilder()
                    .receiveTimeoutSeconds(OUT_OF_REACH_MILLIS / 1000)
                    .build())
            .quic(quic.apply(QuicConfig.builder().enable(true)).build());
    config =
        ProxyConfig.builder()
            .listen(listen.apply(listenBuilder).build())
            .metrics(ProxyConstructBDDTest.NO_METRICS)
            .ipLookup(
                IpLookupConfig.builder()
                    .geoIp2(
                        GeoIp2Config.builder().countryDbPath(countryDatabase.toString()).build())
                    .build())
            .sites(
                Map.of(
                    HOST,
                    SiteConfig.builder()
                        .upstream(
                            UpstreamConfig.builder()
                                .target(Loopback.ADDRESS + ":" + upstream.getAddress().getPort())
                                .build())
                        .protection(
                            ProtectionConfig.builder()
                                .bypass(
                                    new ProtectionBypassConfig(
                                        null,
                                        List.of(Loopback.ADDRESS, MigratingRelay.MIGRATED_ADDRESS),
                                        null))
                                .cookieGates(
                                    List.of(CookieGateConfig.builder().name("gate").build()))
                                .build())
                        .build()))
            .process(ProcessConfigs.shutdown(s -> s.timeoutMillis(OUT_OF_REACH_MILLIS)))
            .requestLog(requestLogConfig)
            .build();
    proxy = new Proxy(config, requestLog);
    Thread thread =
        new Thread(
            () -> {
              try {
                proxy.start();
              } catch (Exception e) {
                throw new RuntimeException(e);
              }
            },
            "proxy-under-test");
    thread.setDaemon(true);
    thread.start();
    await("TLS listener accepts", this::tlsListenerAccepts);
    if (config.listen().quic().enable()) {
      await("QUIC listener is bound", () -> proxy.quicListener() != null);
    }
  }

  private boolean tlsListenerAccepts() {
    try (Socket probe = new Socket()) {
      probe.connect(quicAddress(), (int) EVENT_TIMEOUT.toMillis());
      return true;
    } catch (IOException notUpYet) {
      return false;
    }
  }
}
