package org.sensepitch.edge;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/// The download sources of [ScratchDownloads] on loopback, a JDK `HttpServer`: answers each path
/// with the [Reply] the test set, `404` without one, and records the requests, see [#requests()].
/// A reply can hold its body on a latch, so a test sees a download in progress.
///
/// @author Jens Wilke
final class FakeDownloadServer implements AutoCloseable {

  /// The path of the crawler release below the server, see [#knownCrawlersUri()]
  static final String CRAWLERS_PATH = "/crawlers/";

  /// Where the IPinfo download redirects to, as IPinfo's signed CDN URL
  static final String SIGNED_DATABASE_PATH = "/signed/ipinfo_lite.mmdb";

  static final int NOT_FOUND = 404;

  /// A recorded request
  ///
  /// @param path the path with the query
  /// @param ifModifiedSince the header, `null` without it
  record Request(String path, String ifModifiedSince) {}

  /// An answer
  ///
  /// @param headers response headers, e.g. `Last-Modified` or `Location`
  /// @param hold `null`, or a latch the body waits for after the headers are sent
  record Reply(int status, byte[] body, Map<String, String> headers, CountDownLatch hold) {

    static Reply ok(byte[] body) {
      return new Reply(200, body, Map.of(), null);
    }

    static Reply status(int status) {
      return new Reply(status, new byte[0], Map.of(), null);
    }

    Reply withHeader(String name, String value) {
      Map<String, String> more = new ConcurrentHashMap<>(headers);
      more.put(name, value);
      return new Reply(status, body, more, hold);
    }

    Reply holdBodyOn(CountDownLatch latch) {
      return new Reply(status, body, headers, latch);
    }
  }

  private final HttpServer server;
  private final Map<String, Reply> repliesByPath = new ConcurrentHashMap<>();
  private final BlockingQueue<Request> requests = new LinkedBlockingQueue<>();

  FakeDownloadServer() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", this::handle);
    server.start();
  }

  /// The base of the crawler release on this server, for [KnownCrawlersDownload#baseUri()]
  URI knownCrawlersUri() {
    return ipInfoUri().resolve(CRAWLERS_PATH);
  }

  /// The base of the IPinfo API on this server, for [IpInfoDownload#baseUri()]
  URI ipInfoUri() {
    return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
  }

  /// Answers `path`, with the query for the IPinfo paths, with `reply`
  void reply(String path, Reply reply) {
    repliesByPath.put(path, reply);
  }

  /// Serves a tier zip of the crawler release
  void crawlerZip(String tier, Reply reply) {
    reply(CRAWLERS_PATH + KnownCrawlersDownload.FILE_PREFIX + tier + ".zip", reply);
  }

  /// The IPinfo database with a redirect to a signed URL, as IPinfo serves it, and its checksums
  ///
  /// @param token the token the requests must carry, other requests get `404`
  void ipInfoDatabase(String token, byte[] database) {
    String query = "?token=" + token;
    reply(
        "/" + IpInfoDownload.DATABASE_PATH + query,
        Reply.status(302).withHeader("Location", SIGNED_DATABASE_PATH));
    reply(SIGNED_DATABASE_PATH, Reply.ok(database));
    reply("/" + IpInfoDownload.CHECKSUMS_PATH + query, Reply.ok(checksums(database)));
  }

  /// The answer of IPinfo's checksum endpoint, as documented
  static byte[] checksums(byte[] database) {
    String sha256 = HexFormat.of().formatHex(Digests.sha256(database));
    return ("{\"checksums\": {\"md5\": \"x\", \"sha1\": \"x\", \"sha256\": \"" + sha256 + "\"}}")
        .getBytes(StandardCharsets.UTF_8);
  }

  /// The requests in their order; recorded before the answer is sent, so a request is here when
  /// the download that sent it returned
  BlockingQueue<Request> requests() {
    return requests;
  }

  /// Waits for the next request, see "React on the event" in `AGENTS.md`
  Request awaitRequest() throws InterruptedException {
    Request request = requests.poll(TestingParameters.EVENT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    if (request == null) {
      throw new AssertionError("no request within " + TestingParameters.EVENT_TIMEOUT);
    }
    return request;
  }

  private void handle(HttpExchange exchange) throws IOException {
    URI uri = exchange.getRequestURI();
    String path = uri.getRawPath() + (uri.getRawQuery() != null ? "?" + uri.getRawQuery() : "");
    requests.add(new Request(path, exchange.getRequestHeaders().getFirst("If-Modified-Since")));
    Reply reply = repliesByPath.getOrDefault(path, Reply.status(NOT_FOUND));
    reply.headers().forEach(exchange.getResponseHeaders()::add);
    boolean hasBody = reply.body().length > 0;
    exchange.sendResponseHeaders(reply.status(), hasBody ? reply.body().length : -1);
    try (OutputStream out = exchange.getResponseBody()) {
      if (reply.hold() != null) {
        out.flush();
        awaitUninterruptibly(reply.hold());
      }
      out.write(reply.body());
    }
  }

  private static void awaitUninterruptibly(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Override
  public void close() {
    TestingParameters.stop(server);
  }
}
