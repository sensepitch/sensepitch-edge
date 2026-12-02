package org.sensepitch.edge;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/// Sends the requests of a [DownloadSource], each bounded by a timeout for the complete response
/// including its body. The timeout of the JDK `HttpRequest` ends with the response headers, a body
/// that stalls would hold the download thread without end.
///
/// @param client the JDK HTTP client of [ScratchDownloads], following redirects
/// @param timeout bound of one request with its complete response
/// @author Jens Wilke
record DownloadClient(HttpClient client, Duration timeout) {

  /// Sends the request and waits for the complete response. A request that runs out of time or
  /// is interrupted is cancelled, which aborts the exchange (JDK `HttpClient.sendAsync`).
  ///
  /// @throws DownloadException if the request fails or does not complete within the timeout
  /// @throws InterruptedException if the thread is interrupted, by [ScratchDownloads#close()]
  <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
      throws IOException, InterruptedException {
    CompletableFuture<HttpResponse<T>> response = client.sendAsync(request, handler);
    try {
      return response.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      response.cancel(true);
      throw new DownloadException("no complete response within " + timeout.toSeconds() + " s");
    } catch (InterruptedException e) {
      response.cancel(true);
      throw e;
    } catch (ExecutionException e) {
      throw new DownloadException(e.getCause().getClass().getName(), e.getCause());
    }
  }
}
