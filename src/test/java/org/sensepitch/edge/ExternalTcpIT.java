package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.sensepitch.edge.TestingParameters.EVENT_TIMEOUT;
import static org.sensepitch.edge.TestingParameters.EVENT_TIMEOUT_SECONDS;
import static org.sensepitch.edge.TestingParameters.TEST_TIMEOUT_SECONDS;
import static org.sensepitch.edge.TestingParameters.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.netty.util.concurrent.EventExecutor;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/// Boots the proxy on a real TCP port with TLS.
///
/// @author Raid Thabet
@Timeout(TEST_TIMEOUT_SECONDS)
// alone: captures the log of all threads, the proxy logs from its event loops
@Isolated
class ExternalTcpIT {

  private final short ALWAYS_CLOSED_PORT = 1;

  private Proxy proxy;
  private int port;
  private final RequestLogCapture requestLog = new RequestLogCapture();

  @RegisterExtension LogCapture logs = LogCapture.ofAllThreads();

  /// Plain HTTP upstream, records the `traceparent` header of each request it receives, and the
  /// request as `method path body`
  private HttpServer upstream;

  private final BlockingQueue<String> upstreamTraceparents = new LinkedBlockingQueue<>();

  private final BlockingQueue<String> upstreamRequests = new LinkedBlockingQueue<>();

  @BeforeEach
  void startProxy() throws Exception {
    upstream = Loopback.httpServer();
    upstream.createContext(
        "/",
        exchange -> {
          String traceparent = exchange.getRequestHeaders().getFirst(TraceContext.TRACEPARENT);
          upstreamTraceparents.add(traceparent != null ? traceparent : "missing");
          upstreamRequests.add(
              exchange.getRequestMethod()
                  + " "
                  + exchange.getRequestURI()
                  + " "
                  + new String(
                      exchange.getRequestBody().readAllBytes(), StandardCharsets.US_ASCII));
          byte[] body = "from upstream".getBytes(StandardCharsets.US_ASCII);
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    upstream.start();
    // probed after the helper servers have their ports: probed earlier, one of them could be
    // given the port just released, the proxy then fails to bind and the test talks to the helper
    port = Loopback.freePort();

    ProxyConfig config =
        ProxyConfig.builder()
            .listen(
                ListenConfig.builder()
                    .ssl(
                        SslConfig.builder()
                            .keyPath("classpath:ssl/test.key")
                            .certPath("classpath:ssl/test.crt")
                            .build())
                    .address("127.0.0.1")
                    .httpsPort(port)
                    .build())
            .sites(
                Map.of(
                    "example.com",
                    SiteConfig.builder()
                        .response(ResponseConfig.builder().text("a test response").build())
                        .protection(ProtectionConfig.builder().disable(true).build())
                        .build(),
                    "upstream.com",
                    SiteConfig.builder()
                        .upstream(
                            UpstreamConfig.builder()
                                .target("127.0.0.1:" + upstream.getAddress().getPort())
                                .build())
                        .protection(ProtectionConfig.builder().disable(true).build())
                        .build(),
                    // port 1 is closed, so forwarding here fails
                    "deadupstream.com",
                    SiteConfig.builder()
                        .upstream(
                            UpstreamConfig.builder()
                                .target("127.0.0.1:" + ALWAYS_CLOSED_PORT)
                                .build())
                        .protection(ProtectionConfig.builder().disable(true).build())
                        .build()))
            .metrics(MetricsConfig.builder().disabled(true).build())
            // the only place the fingerprint is taken from a real ClientHello in the pipeline
            .fingerprint(
                FingerprintConfig.builder().ja4(Ja4Config.builder().enable(true).build()).build())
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

    awaitListening();
    // the proxy logs after binding the port, wait for it, so the startup messages are not
    // captured after the clear
    logs.awaitMessage(Proxy.class, "Proxy listening");
    // clear only now, so startup and the readiness probe stay out of the assertions
    logs.clear();
  }

  @AfterEach
  void stopProxy() throws Exception {
    proxy.shutdown();
    TestingParameters.stop(upstream);
  }

  @Test
  void handshakePresentsWildcardCertificateOnlyForMatchingSni() throws Exception {
    ProxyConfig config = proxy.state().config();
    SslConfig exact = config.listen().ssl();
    var wildcard = exact.toBuilder().certPath("classpath:ssl/wildcard.crt").build();
    var listen =
        config.listen().toBuilder()
            .snis(
                List.of(
                    new SniConfig("*.example.org", wildcard),
                    new SniConfig("api.example.org", exact)))
            .build();
    assertThat(proxy.reload(config.toBuilder().listen(listen).build()).applied()).isTrue();
    assertThat(peerSubject("shop.example.org")).isEqualTo("CN=*.example.org");
    assertThat(peerSubject("api.example.org")).isEqualTo("CN=localhost");
    assertThat(peerSubject("nested.shop.example.org")).isEqualTo("CN=localhost");
  }

  /// Completes a handshake with the requested SNI and reads the certificate from the wire.
  private String peerSubject(String host) throws Exception {
    try (SSLSocket socket = tlsSocket()) {
      SSLParameters parameters = socket.getSSLParameters();
      parameters.setServerNames(List.of(new SNIHostName(host)));
      socket.setSSLParameters(parameters);
      socket.startHandshake();
      var cert = (X509Certificate) socket.getSession().getPeerCertificates()[0];
      return cert.getSubjectX500Principal().getName();
    }
  }

  /// The upstream receives the trace context the edge assigned, and the request log reports the
  /// same span id, plus the data only a real TLS connection has: the TLS details and the JA4
  /// fingerprint of the ClientHello, which replaces the one the client sent
  @Test
  void upstreamReceivesTraceparentOfRequestLog() throws Exception {
    String clientTraceparent = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";
    try (SSLSocket socket = tlsSocket()) {
      socket.startHandshake();
      socket
          .getOutputStream()
          .write(
              ("GET /path?q=1 HTTP/1.1\r\nHost: upstream.com\r\nConnection: close\r\n"
                      + "traceparent: "
                      + clientTraceparent
                      + "\r\n"
                      + Ja4HeaderHandler.JA4_HEADER
                      + ": spoofed\r\n\r\n")
                  .getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();
      String response =
          new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
      assertThat(response).startsWith("HTTP/1.1 200").contains("from upstream");
    }
    TraceContext forwarded =
        TraceContext.parse(upstreamTraceparents.poll(EVENT_TIMEOUT_SECONDS, TimeUnit.SECONDS));
    assertThat(forwarded).as("valid traceparent forwarded").isNotNull();
    assertThat(forwarded.traceId())
        .as("client trace is not trusted by default")
        .isNotEqualTo("0af7651916cd43dd8448eb211c80319c");
    JsonNode record = new ObjectMapper().readTree(awaitRequestLog());
    assertThat(record.get("trace_id").asText()).isEqualTo(forwarded.traceId());
    assertThat(record.get("span_id").asText()).isEqualTo(forwarded.spanId());
    assertThat(record.get("http.request.header.traceparent").get(0).asText())
        .isEqualTo(clientTraceparent);
    assertThat(record.get("client.address").asText()).isEqualTo("127.0.0.1");
    assertThat(record.get("client.port").asInt()).isPositive();
    assertThat(record.get("server.address").asText()).isEqualTo("upstream.com");
    assertThat(record.get("server.port").asInt()).isEqualTo(port);
    assertThat(record.get("url.scheme").asText()).isEqualTo("https");
    assertThat(record.get("url.path").asText()).isEqualTo("/path");
    assertThat(record.get("url.query").asText()).isEqualTo("q=1");
    assertThat(record.get("tls.protocol.name").asText()).isEqualTo("tls");
    assertThat(record.get("tls.protocol.version").asText()).isIn("1.2", "1.3");
    assertThat(record.get("tls.cipher").asText()).startsWith("TLS_");
    assertThat(record.get(SensepitchLogFields.TLS_CLIENT_JA4).asText())
        .matches("t1[23][di]\\d{4}\\w{2}_[0-9a-f]{12}_[0-9a-f]{12}");
    assertThat(record.get("http.response.status_code").asInt()).isEqualTo(200);
    assertThat(record.get("sensepitch.upstream.name").asText())
        .isEqualTo("sites.upstream.com.upstream");
    assertThat(record.get("sensepitch.upstream.target").asText())
        .isEqualTo("127.0.0.1:" + upstream.getAddress().getPort());
  }

  /// A client that names the framing header of its body as a connection option cannot make the
  /// edge drop it: the upstream reads the body as the body of the request, not as a request of
  /// its own on the pooled connection, and the next request of the client is the next one the
  /// upstream sees, see [DownstreamHandler#stripHopByHopHeaders]
  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"Content-Length", "Transfer-Encoding"})
  void framingHeaderNamedInConnectionIsKept(String framing) throws Exception {
    String smuggled = "GET /smuggled HTTP/1.1\r\nHost: upstream.com\r\n\r\n";
    String body =
        framing.equals("Content-Length")
            ? "Content-Length: " + smuggled.length() + "\r\n\r\n" + smuggled
            : "Transfer-Encoding: chunked\r\n\r\n"
                + Integer.toHexString(smuggled.length())
                + "\r\n"
                + smuggled
                + "\r\n0\r\n\r\n";
    try (SSLSocket socket = tlsSocket()) {
      socket.startHandshake();
      OutputStream out = socket.getOutputStream();
      out.write(
          ("POST /submit HTTP/1.1\r\nHost: upstream.com\r\nConnection: " + framing + "\r\n" + body)
              .getBytes(StandardCharsets.US_ASCII));
      out.flush();
      assertThat(readResponse(socket)).startsWith("HTTP/1.1 200");
      out.write(
          "GET /next HTTP/1.1\r\nHost: upstream.com\r\nConnection: close\r\n\r\n"
              .getBytes(StandardCharsets.US_ASCII));
      out.flush();
      assertThat(new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII))
          .startsWith("HTTP/1.1 200");
    }
    assertThat(upstreamRequests.poll(EVENT_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        .isEqualTo("POST /submit " + smuggled);
    assertThat(upstreamRequests.poll(EVENT_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        .isEqualTo("GET /next ");
    assertThat(upstreamRequests).isEmpty();
  }

  /// Reads one response of the upstream, whose body is `from upstream`, and leaves the connection
  /// open for the next request
  private static String readResponse(SSLSocket socket) throws IOException {
    InputStream in = socket.getInputStream();
    StringBuilder response = new StringBuilder();
    while (!response.toString().endsWith("from upstream")) {
      int b = in.read();
      if (b < 0) {
        break;
      }
      response.append((char) b);
    }
    return response.toString();
  }

  /// The record is written when the response is sent, which can be after the client read it
  private String awaitRequestLog() throws Exception {
    return requestLog.awaitLine("request log record is written", line -> true);
  }

  @Test
  void garbageIsDroppedSilently() throws Exception {
    sendGarbage();
    assertNothingLogged();
  }

  @Test
  void serverSurvivesGarbage() throws Exception {
    sendGarbage();
    try (SSLSocket socket = tlsSocket()) {
      socket.startHandshake();
    }
    assertNothingLogged();
  }

  /// A handshake error has no request, its ingress is the TLS server name: the `SniHandler`
  /// delivers it to [SanitizeHostHandler] in the real pipeline. Bytes that are no TLS have no
  /// server name.
  @Test
  void handshakeErrorIngressIsTheServerName() throws Exception {
    try (SSLSocket socket = tlsSocket()) {
      SSLParameters parameters = socket.getSSLParameters();
      parameters.setServerNames(List.of(new SNIHostName("example.com")));
      // the test certificate is RSA, so the server cannot agree on an ECDSA suite
      parameters.setProtocols(new String[] {"TLSv1.2"});
      parameters.setCipherSuites(new String[] {"TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256"});
      socket.setSSLParameters(parameters);
      socket.startHandshake();
      throw new IllegalStateException("handshake expected to fail");
    } catch (SSLException expected) {
      // the server rejected the handshake
    }
    sendGarbage();
    awaitHandshakeErrors("example.com");
    awaitHandshakeErrors(SanitizeHostHandler.MISSING_HOST);
  }

  /// Waits until a handshake error of the ingress was counted, the proxy counts asynchronously.
  /// Polls the metric: a TLS decoder error or a reset in the handshake is counted only, no log
  /// record could wake the test, see [ExceptionHandler].
  private void awaitHandshakeErrors(String ingress) throws Exception {
    String prefix =
        "sensepitch_ingress_request_errors_total{ingress=\"" + ingress + "\",phase=\"handshake\"";
    await(
        "handshake error is counted for " + ingress,
        () ->
            new ScrapedMetrics(proxy.metricsRegistry().scrape())
                .getPrometheusExpositionText()
                .contains(prefix));
  }

  @Test
  void respondsWithText() throws Exception {
    try (SSLSocket socket = tlsSocket()) {
      socket.startHandshake();
      socket
          .getOutputStream()
          .write(
              "GET / HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n"
                  .getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();

      // Connection: close ends the stream, so read to EOF
      String response =
          new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
      assertThat(response).startsWith("HTTP/1.1 200");
      assertThat(response).contains("a test response");
      assertNothingLogged();
    }
  }

  @Test
  void respondsWithTextHttp10() throws Exception {
    try (SSLSocket socket = tlsSocket()) {
      socket.startHandshake();
      socket
          .getOutputStream()
          .write("GET / HTTP/1.0\r\nHost: example.com\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();

      String response =
          new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
      assertThat(response).startsWith("HTTP/1.1 200");
      assertThat(response).contains("a test response");
      assertNothingLogged();
    }
  }

  @Test
  void deadUpstreamIsInTheRequestLog() throws Exception {
    try (SSLSocket socket = tlsSocket()) {
      socket.startHandshake();
      socket
          .getOutputStream()
          .write(
              "GET / HTTP/1.1\r\nHost: deadupstream.com\r\nConnection: close\r\n\r\n" // http 1.0
                  // version
                  // (separate
                  // test)
                  .getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();
      awaitUpstreamFailureHandled(socket);
    }
    assertUpstreamFailureInTheRequestLog();
  }

  @Test
  void deadUpstreamIsInTheRequestLogHttp10() throws Exception {
    try (SSLSocket socket = tlsSocket()) {
      socket.startHandshake();
      socket
          .getOutputStream()
          .write(
              "GET / HTTP/1.0\r\nHost: deadupstream.com\r\n\r\n"
                  .getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();
      awaitUpstreamFailureHandled(socket);
    }
    assertUpstreamFailureInTheRequestLog();
  }

  /// The upstream connect fails asynchronously, so the log is not written yet when the request has
  /// been flushed. Reading the fallback response to EOF is the observable proof that the proxy is
  /// done with the failed upstream, which puts the log write in the queue that
  /// [#drainEventLoops()] then drains.
  private void awaitUpstreamFailureHandled(SSLSocket socket) throws Exception {
    assertThat(socket.getInputStream().readAllBytes())
        .describedAs("proxy must answer even when the upstream is dead")
        .isNotEmpty();
    drainEventLoops();
  }

  /// The failed connect is in the request log with its outcome and cause, so the diagnostic log has
  /// no line for it, see [ProxyLogger] "Levels"
  private void assertUpstreamFailureInTheRequestLog() throws Exception {
    assertThat(awaitRequestLog())
        .contains("\"sensepitch.request.outcome\":\"upstream_connect_failed\"", "\"error.type\":");
    assertThat(proxyMessages()).isEmpty();
  }

  private void assertNothingLogged() throws InterruptedException {
    drainEventLoops();
    assertThat(proxyMessages()).describedAs("proxy must stay silent for malformed input").isEmpty();
  }

  // the group is owned and closed by the proxy, the test only borrows it
  @SuppressWarnings("resource")
  private void drainEventLoops() throws InterruptedException {
    for (EventExecutor executor : proxy.eventLoopGroup()) {
      assertThat(executor.submit(() -> {}).await(EVENT_TIMEOUT_SECONDS, TimeUnit.SECONDS))
          .describedAs("event loop did not drain")
          .isTrue();
    }
  }

  /// Messages of the proxy's own loggers, Netty and other libraries are not of interest here
  private List<String> proxyMessages() {
    return logs.messages("org.sensepitch.edge");
  }

  /// Writes bytes that are not a valid TLS ClientHello, then expects the peer to hang up.
  private void sendGarbage() throws IOException {
    byte[] bytes = new byte[512];
    new Random(42).nextBytes(bytes);
    try (Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress("127.0.0.1", port), (int) EVENT_TIMEOUT.toMillis());
      socket.setSoTimeout((int) EVENT_TIMEOUT.toMillis());
      socket.getOutputStream().write(bytes);
      socket.getOutputStream().flush();
      try {
        assertThat(socket.getInputStream().read()).isEqualTo(-1);
      } catch (IOException expectedOnReset) {
        // connection reset counts as a clean drop
      }
    }
  }

  private SSLSocket tlsSocket() throws Exception {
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
    SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket();
    socket.connect(new InetSocketAddress("127.0.0.1", port), (int) EVENT_TIMEOUT.toMillis());
    socket.setSoTimeout((int) EVENT_TIMEOUT.toMillis());
    return socket;
  }

  /// Waits for startup logging before clearing the capture for a test.
  /// Waits for the listener before a test opens its client connection.
  private void awaitListening() throws Exception {
    await(
        "proxy binds port " + port,
        () -> {
          try (Socket probe = new Socket()) {
            probe.connect(new InetSocketAddress("127.0.0.1", port), (int) EVENT_TIMEOUT.toMillis());
            return true;
          } catch (IOException notUpYet) {
            return false;
          }
        });
  }
}
