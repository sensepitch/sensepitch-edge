package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;

/// The timeout of [DownloadClient] covers the body: a server that sends the headers and holds the
/// body ends the request with a [DownloadException]. Waits real time, the timeout, so it is an
/// `*IT`; the other paths of the client are in `ScratchDownloadsTest`.
///
/// @author Jens Wilke
class DownloadClientIT {

  static final Duration TIMEOUT = Duration.ofSeconds(1);

  @Test
  void stalledBodyRunsIntoTheTimeout() throws Exception {
    CountDownLatch body = new CountDownLatch(1);
    try (FakeDownloadServer server = new FakeDownloadServer();
        HttpClient client = HttpClient.newHttpClient()) {
      server.reply("/stalled", FakeDownloadServer.Reply.ok(new byte[] {1}).holdBodyOn(body));
      HttpRequest request = HttpRequest.newBuilder(server.ipInfoUri().resolve("stalled")).build();
      try {
        assertThatThrownBy(
                () ->
                    new DownloadClient(client, TIMEOUT)
                        .send(request, HttpResponse.BodyHandlers.ofByteArray()))
            .isInstanceOf(DownloadException.class)
            .hasMessage("no complete response within 1 s");
      } finally {
        body.countDown();
      }
    }
  }
}
