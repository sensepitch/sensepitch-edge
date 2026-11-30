package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.sensepitch.edge.TestingParameters.EVENT_TIMEOUT;
import static org.sensepitch.edge.TestingParameters.TEST_TIMEOUT_SECONDS;
import static org.sensepitch.edge.TestingParameters.await;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Locale;
import java.util.Map;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/// The plain HTTP listener on a real TCP port: `listen.httpPort` opens a second listener that
/// answers with a permanent redirect to the HTTPS URL on `listen.httpsPort`, and both listeners
/// close on shutdown. The redirect target itself is covered by
/// [HttpToHttpsRedirectHandlerBDDTest].
///
/// The tests named `earlyAnswer...` check the staged close of [LingeringClose] on both listeners:
/// an answer sent on the request head no longer closes the connection at once, which made a client
/// still sending its body get a reset (RFC 9112 section 9.6). The client can finish a body below
/// [ConnectionConfig#lingerMaxBytes()] and reads the answer; a larger body ends at that bound. See
/// `doc/design/lingering-close-draft.md`.
///
/// @author Jens Wilke
@Timeout(TEST_TIMEOUT_SECONDS)
class PlainHttpListenerIT {

  /// The body the `earlyAnswer...` tests try to send, far above any socket buffer
  private static final long BODY_LIMIT = 256L * 1024 * 1024;

  /// A body above the socket buffers of a TLS connection but below the default
  /// [ConnectionConfig#lingerMaxBytes()] with the rest of a large head: the client can send it
  /// after an early answer
  private static final int LINGER_BODY_BYTES = 1024 * 1024;

  /// One write of such a body
  private static final byte[] BODY_PIECE = new byte[64 * 1024];

  /// A body that fits into the socket buffers, the control case
  private static final byte[] SMALL_BODY = new byte[1000];

  /// A header value far above the default [ConnectionConfig#maxHeaderSize()] of 8192 bytes
  private static final int LARGE_HEADER_BYTES = 60 * 1024;

  private Proxy proxy;
  private int httpsPort;
  private int httpPort;

  @AfterEach
  void stopProxy() {
    if (proxy != null) {
      proxy.shutdown();
    }
  }

  void startProxy() throws Exception {
    httpsPort = Loopback.freePort();
    httpPort = Loopback.freePort();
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
                    .httpsPort(httpsPort)
                    .httpPort(httpPort)
                    .build())
            .sites(
                Map.of(
                    "example.com",
                    SiteConfig.builder()
                        .response(ResponseConfig.builder().text("a test response").build())
                        .protection(ProtectionConfig.builder().disable(true).build())
                        .build()))
            .metrics(MetricsConfig.builder().disabled(true).build())
            .build();
    proxy = new Proxy(config, new RequestLogCapture());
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
  }

  @Test
  void plainHttpRequestGetsPermanentRedirect() throws Exception {
    startProxy();
    try (Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress("127.0.0.1", httpPort), (int) EVENT_TIMEOUT.toMillis());
      socket.setSoTimeout((int) EVENT_TIMEOUT.toMillis());
      socket
          .getOutputStream()
          .write(
              "GET /path?q=1 HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n"
                  .getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();
      String response =
          new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
      assertThat(response).startsWith("HTTP/1.1 308");
      assertThat(response.toLowerCase(Locale.ROOT))
          .contains("location: https://example.com:" + httpsPort + "/path?q=1");
    }
  }

  /// The plain listener answers a `POST` on its head with the 308 and shuts down its output: the
  /// client reads the 308 and the end of the stream first, then sends its body, which the edge
  /// drops. Without the staged close the edge had closed the socket and the body got a reset.
  @Test
  void earlyAnswerLetsAClientFinishItsBody() throws Exception {
    startProxy();
    try (Socket socket = plainSocket()) {
      OutputStream out = socket.getOutputStream();
      out.write(
          ("POST /upload HTTP/1.1\r\nHost: example.com\r\nContent-Length: "
                  + LINGER_BODY_BYTES
                  + "\r\n\r\n")
              .getBytes(StandardCharsets.US_ASCII));
      out.flush();
      String response =
          new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
      assertThat(response).startsWith("HTTP/1.1 308");
      out.write(new byte[LINGER_BODY_BYTES]);
      out.flush();
      socket.shutdownOutput();
    }
  }

  /// A body far above the default [ConnectionConfig#lingerMaxBytes()]: the edge closes when more
  /// than that was dropped, so the client's write fails, but only after it wrote more than the
  /// bound. The 308 is checked when it can be read before the reset.
  @Test
  @Timeout(value = TEST_TIMEOUT_SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void earlyAnswerEndsAtTheByteBound() throws Exception {
    startProxy();
    try (Socket socket = plainSocket()) {
      String head =
          "POST /upload HTTP/1.1\r\nHost: example.com\r\nContent-Length: "
              + BODY_LIMIT
              + "\r\n\r\n";
      long written =
          assertWriteFailsBeforeTheBodyIsWritten(socket, head.getBytes(StandardCharsets.US_ASCII));
      assertThat(written).isGreaterThan(ConnectionConfig.DEFAULT.lingerMaxBytes());
      assertStatusIfReadable(socket, "HTTP/1.1 308");
    }
  }

  /// A body that fits into the socket buffers is written completely, also before the staged close,
  /// and the 308 is read.
  @Test
  void earlyAnswerToASmallBodyIsRead() throws Exception {
    startProxy();
    try (Socket socket = plainSocket()) {
      OutputStream out = socket.getOutputStream();
      out.write(
          ("POST /upload HTTP/1.1\r\nHost: example.com\r\nContent-Length: "
                  + SMALL_BODY.length
                  + "\r\n\r\n")
              .getBytes(StandardCharsets.US_ASCII));
      out.write(SMALL_BODY);
      out.flush();
      String response =
          new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
      assertThat(response).startsWith("HTTP/1.1 308");
    }
  }

  /// The TLS listener answers a head over [ConnectionConfig#maxHeaderSize()] with 431 while the
  /// client still sends the rest of the head and the body, then sends `close_notify` and shuts down
  /// its output: the client writes everything and reads the 431. Without the staged close the
  /// write failed with a reset after 0.3 to 0.9 MB (measured 2026-11-29).
  @Test
  void earlyAnswerOnTlsLetsAClientFinishItsBody() throws Exception {
    startProxy();
    try (SSLSocket socket = tlsSocket()) {
      OutputStream out = socket.getOutputStream();
      out.write(
          ("POST /upload HTTP/1.1\r\nHost: example.com\r\nX-Large: "
                  + "a".repeat(LARGE_HEADER_BYTES)
                  + "\r\nContent-Length: "
                  + LINGER_BODY_BYTES
                  + "\r\n\r\n")
              .getBytes(StandardCharsets.US_ASCII));
      out.write(new byte[LINGER_BODY_BYTES]);
      out.flush();
      String response =
          new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
      assertThat(response).startsWith("HTTP/1.1 431");
    }
  }

  @Test
  void shutdownClosesBothListeners() throws Exception {
    startProxy();
    proxy.shutdown();
    for (int port : new int[] {httpPort, httpsPort}) {
      try (Socket probe = new Socket()) {
        assertThatThrownBy(
                () ->
                    probe.connect(
                        new InetSocketAddress("127.0.0.1", port), (int) EVENT_TIMEOUT.toMillis()))
            .isInstanceOf(IOException.class);
      }
    }
  }

  /// Writes `head`, then a body of [#BODY_LIMIT] bytes in [#BODY_PIECE] pieces, and expects a write
  /// to fail before all of it is written. The limit is far above any socket buffer, so a server
  /// that stops reading without closing would block the write instead; the separate thread of
  /// `@Timeout` ends the test then, and the shutdown after it releases the write.
  ///
  /// @return the body bytes written before the failed write
  private static long assertWriteFailsBeforeTheBodyIsWritten(Socket socket, byte[] head) {
    long[] written = {0};
    assertThatThrownBy(
            () -> {
              OutputStream out = socket.getOutputStream();
              out.write(head);
              while (written[0] < BODY_LIMIT) {
                out.write(BODY_PIECE);
                written[0] += BODY_PIECE.length;
              }
              out.flush();
            })
        .as("write of a %d byte body after the early answer", BODY_LIMIT)
        .isInstanceOf(IOException.class);
    assertThat(written[0]).isLessThan(BODY_LIMIT);
    return written[0];
  }

  /// Reads the status line, if the answer reached the client before the reset, and checks it.
  /// Nothing is asserted when the reset or the end of the stream comes first.
  private static void assertStatusIfReadable(Socket socket, String expectedStatus) {
    StringBuilder line = new StringBuilder();
    try {
      InputStream in = socket.getInputStream();
      int c;
      while ((c = in.read()) >= 0 && c != '\r') {
        line.append((char) c);
      }
      if (c < 0) {
        return;
      }
    } catch (IOException resetBeforeTheAnswer) {
      return;
    }
    assertThat(line.toString()).startsWith(expectedStatus);
  }

  private Socket plainSocket() throws IOException {
    Socket socket = new Socket();
    socket.connect(new InetSocketAddress("127.0.0.1", httpPort), (int) EVENT_TIMEOUT.toMillis());
    socket.setSoTimeout((int) EVENT_TIMEOUT.toMillis());
    return socket;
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
    socket.connect(new InetSocketAddress("127.0.0.1", httpsPort), (int) EVENT_TIMEOUT.toMillis());
    socket.setSoTimeout((int) EVENT_TIMEOUT.toMillis());
    socket.startHandshake();
    return socket;
  }

  /// Waits for both listeners before a test opens its client connection.
  private void awaitListening() throws Exception {
    for (int port : new int[] {httpsPort, httpPort}) {
      await(
          "proxy binds port " + port,
          () -> {
            try (Socket probe = new Socket()) {
              probe.connect(
                  new InetSocketAddress("127.0.0.1", port), (int) EVENT_TIMEOUT.toMillis());
              return true;
            } catch (IOException notUpYet) {
              return false;
            }
          });
    }
  }
}
