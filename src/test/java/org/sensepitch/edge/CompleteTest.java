package org.sensepitch.edge;

import static io.netty.handler.codec.http.HttpMethod.GET;
import static io.netty.handler.codec.http.HttpVersion.HTTP_1_1;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.ReferenceCounted;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.serenitybdd.annotations.Step;
import net.serenitybdd.junit5.SerenityJUnit5Extension;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/// @author Jens Wilke
@ExtendWith(SerenityJUnit5Extension.class)
class CompleteTest {

  static final ProxyConfig COMMON_CONFIG =
      ProxyConfig.builder()
          .listen(
              ListenConfig.builder()
                  .ssl(
                      SslConfig.builder()
                          .keyPath("classpath:ssl/test.key")
                          .certPath("classpath:ssl/test.crt")
                          .build())
                  .hosts(List.of("unserviced-domain.com"))
                  .build())
          .unservicedHost(
              UnservicedHostConfig.builder().defaultLocation("https://sensepitch.io").build())
          .protection(
              ProtectionConfig.builder()
                  .deflector(
                      DeflectorConfig.builder()
                          .tokenGenerators(
                              List.of(
                                  AdmissionTokenGeneratorConfig.builder()
                                      .prefix("X")
                                      .secret(SecretConfig.builder().value("munich").build())
                                      .build()))
                          .build())
                  .build())
          .sites(
              Map.of(
                  "example.com",
                  SiteConfig.builder()
                      .response(ResponseConfig.builder().text("a test response").build())
                      .protection(ProtectionConfig.builder().disable(true).build())
                      .build(),
                  "withprotection.com",
                  SiteConfig.builder()
                      .response(ResponseConfig.builder().text("a test response").build())
                      .build()))
          .metrics(MetricsConfig.builder().disabled(true).build())
          .build();

  Steps steps = new Steps().given_initialized_proxy_with(COMMON_CONFIG);

  @Test
  void deflected() {
    steps
        .when_requesting("withprotection.com", "/")
        .then_the_response_status_is(HttpResponseStatus.FORBIDDEN);
  }

  /// The IP traits header is set by the proxy. A client sending it must not be able to pass as a
  /// crawler and skip the protection.
  @Test
  void forgedIpTraitsHeaderDoesNotBypassProtection() {
    ProxyConfig config =
        COMMON_CONFIG.toBuilder()
            .protection(
                COMMON_CONFIG.protection().toBuilder()
                    .deflector(
                        COMMON_CONFIG.protection().deflector().toBuilder()
                            .detectCrawler(DetectCrawlerConfig.builder().build())
                            .build())
                    .build())
            .build();
    steps = new Steps().given_initialized_proxy_with(config);
    steps
        .when_requesting_with_headers(
            "withprotection.com",
            "/",
            Map.of(
                HttpHeaderNames.USER_AGENT.toString(),
                "Mozilla/5.0",
                IpTraitsHandler.CRAWLER_VENDOR_HEADER,
                "google",
                IpTraitsHandler.CRAWLER_TIER_HEADER,
                "1"))
        .then_the_response_status_is(HttpResponseStatus.FORBIDDEN);
  }

  @Test
  void testMissingHost() {
    steps
        .when_requesting(null, "anything")
        .then_the_response_status_is(HttpResponseStatus.BAD_REQUEST)
        .then_channel_closed();
  }

  @Test
  void testUnknownHost() {
    steps
        .when_requesting("unknown.com", "anything")
        .then_the_response_status_is(HttpResponseStatus.BAD_REQUEST)
        .then_channel_closed();
  }

  @Test
  void redirectUnserviced() {
    steps
        .when_requesting("unserviced-domain.com", "anything")
        .then_the_response_status_is(HttpResponseStatus.TEMPORARY_REDIRECT)
        .then_the_response_location_header_is("https://sensepitch.io/NOT_FOUND")
        .then_channel_closed();
    steps
        .when_requesting("unserviced-domain.com", "/")
        .then_the_response_status_is(HttpResponseStatus.TEMPORARY_REDIRECT)
        .then_the_response_location_header_is("https://sensepitch.io")
        .then_channel_closed();
  }

  /// The configuration of the www redirect: only `www.example.org` is a site, the bare host
  /// `example.org` is a known host from `listen.hosts`, see `doc/design/www-redirect-draft.md`
  static final ProxyConfig WWW_REDIRECT_CONFIG =
      COMMON_CONFIG.toBuilder()
          .listen(COMMON_CONFIG.listen().toBuilder().hosts(List.of("example.org")).build())
          .sites(
              Map.of(
                  "www.example.org",
                  SiteConfig.builder()
                      .response(ResponseConfig.builder().text("www site").build())
                      .protection(ProtectionConfig.builder().disable(true).build())
                      .build()))
          .build();

  /// The bare host is redirected to `www.` with a permanent `301` for `GET`, keeping the raw path
  /// and query; the host is always the configured `www.` host, also for an absolute-form target
  /// with another host and an origin form that starts with `//`. `/` keeps today's target without
  /// a trailing slash. Each answer closes the connection. See `doc/design/www-redirect-draft.md`.
  @Test
  void wwwRedirectKeepsPathAndQuery() {
    steps = new Steps().given_initialized_proxy_with(WWW_REDIRECT_CONFIG);
    Map<String, String> expected = new LinkedHashMap<>();
    expected.put("/", "https://www.example.org");
    expected.put("/products/42", "https://www.example.org/products/42");
    expected.put("/?utm=x", "https://www.example.org/?utm=x");
    expected.put("/a?b=c", "https://www.example.org/a?b=c");
    expected.put("/a%20b?q=%2F", "https://www.example.org/a%20b?q=%2F");
    expected.put("https://example.org/x", "https://www.example.org/x");
    expected.put("https://other.example/y?z=1", "https://www.example.org/y?z=1");
    expected.put("//other.example/x", "https://www.example.org//other.example/x");
    expected.forEach(
        (target, location) ->
            steps
                .when_requesting("example.org", target)
                .then_the_response_status_is(HttpResponseStatus.MOVED_PERMANENTLY)
                .then_the_response_location_header_is(location)
                .then_the_response_header_is(HttpHeaderNames.CONNECTION, "close")
                .then_channel_closed());
    steps.then_the_request_log_is(
        "GET / 301",
        "GET /products/42 301",
        "GET / 301",
        "GET /a 301",
        "GET /a%20b 301",
        "GET https://example.org/x 301",
        "GET https://other.example/y 301",
        "GET //other.example/x 301");
  }

  /// `HEAD` gets the same `301` as `GET`; the other methods get `308`, which keeps the method and
  /// the body. A target without a path, `OPTIONS *`, leads to the `www.` host itself.
  @Test
  void wwwRedirectStatusByMethod() {
    steps = new Steps().given_initialized_proxy_with(WWW_REDIRECT_CONFIG);
    steps
        .when_requesting_with_method(HttpMethod.HEAD, "example.org", "/a?b=c")
        .then_the_response_status_is(HttpResponseStatus.MOVED_PERMANENTLY)
        .then_the_response_location_header_is("https://www.example.org/a?b=c")
        .then_channel_closed();
    for (HttpMethod method : List.of(HttpMethod.PUT, HttpMethod.DELETE, HttpMethod.OPTIONS)) {
      steps
          .when_requesting_with_method(method, "example.org", "/a?b=c")
          .then_the_response_status_is(HttpResponseStatus.PERMANENT_REDIRECT)
          .then_the_response_location_header_is("https://www.example.org/a?b=c")
          .then_the_response_header_is(HttpHeaderNames.CONNECTION, "close")
          .then_channel_closed();
    }
    steps
        .when_requesting_with_method(HttpMethod.OPTIONS, "example.org", "*")
        .then_the_response_status_is(HttpResponseStatus.PERMANENT_REDIRECT)
        .then_the_response_location_header_is("https://www.example.org")
        .then_channel_closed();
  }

  /// A `POST` to the bare host gets `308`, preserving the method and body on redirect. The
  /// head is answered before the body is read, so the connection lingers and drops the body.
  @Test
  void wwwRedirectOfPostWithBody() {
    steps = new Steps().given_initialized_proxy_with(WWW_REDIRECT_CONFIG);
    steps
        .when_sending_head(HttpMethod.POST, "example.org", "/form?x=1", 5, "hello")
        .then_the_response_status_is(HttpResponseStatus.PERMANENT_REDIRECT)
        .then_the_response_location_header_is("https://www.example.org/form?x=1")
        .then_the_response_header_is(HttpHeaderNames.CONNECTION, "close")
        .then_channel_lingers()
        .then_no_further_response()
        .then_the_request_log_is("POST /form 308");
  }

  /// A `POST` whose body arrives after the head gets the `308` on the head. The connection does not
  /// stay open for another request: its output is shut down after the `308`, and the body is
  /// dropped in front of the codec, see [LingeringClose], so no site answers it.
  @Test
  void wwwRedirectOfPostLingersForTheBody() {
    steps = new Steps().given_initialized_proxy_with(WWW_REDIRECT_CONFIG);
    steps
        .when_sending_head(HttpMethod.POST, "example.org", "/form", 10)
        .then_the_response_status_is(HttpResponseStatus.PERMANENT_REDIRECT)
        .then_the_response_location_header_is("https://www.example.org/form")
        .then_the_response_header_is(HttpHeaderNames.CONNECTION, "close")
        .then_channel_lingers()
        .when_sending_body("hello")
        .when_sending_body("world", true)
        .then_channel_lingers()
        .then_no_further_response()
        .then_the_request_log_is("POST /form 308");
  }

  /// Known limitation of `unservicedHost.defaultLocation`, unlike the www redirect: only the exact
  /// target `/` keeps it, `/` with a query gets `/NOT_FOUND`, see the IDEAS.md bullet of the
  /// `www-redirect-path-research` turn.
  @Test
  void defaultLocationSendsQueryToNotFound() {
    steps
        .when_requesting("unserviced-domain.com", "/?utm=x")
        .then_the_response_status_is(HttpResponseStatus.TEMPORARY_REDIRECT)
        .then_the_response_location_header_is("https://sensepitch.io/NOT_FOUND")
        .then_channel_closed();
  }

  /// With `traceContext.trustTraceparent` the proxy continues the trace the client sent, see
  /// [RequestLoggingHandlerTraceTest] for the handler; by default it starts a new one
  @Test
  void trustedTraceparentIsContinued() {
    String traceId = "0af7651916cd43dd8448eb211c80319c";
    Map<String, String> headers =
        Map.of(TraceContext.TRACEPARENT, "00-" + traceId + "-b7ad6b7169203331-01");
    steps
        .when_requesting_with_headers("example.com", "/", headers)
        .then_the_response_status_is(HttpResponseStatus.OK)
        .then_the_request_log_has_trace_id(traceId, false);
    steps =
        new Steps()
            .given_initialized_proxy_with(
                COMMON_CONFIG.toBuilder()
                    .traceContext(TraceContextConfig.builder().trustTraceparent(true).build())
                    .build());
    steps
        .when_requesting_with_headers("example.com", "/", headers)
        .then_the_response_status_is(HttpResponseStatus.OK)
        .then_the_request_log_has_trace_id(traceId, true);
  }

  @Test
  void responding() {
    steps
        .when_requesting("example.com", "/anything")
        .then_the_response_status_is(HttpResponseStatus.OK)
        .then_expect_content("a test response")
        .then_channel_open()
        .when_requesting("example.com", "/another")
        .then_the_response_status_is(HttpResponseStatus.OK)
        .then_expect_content("a test response")
        .then_channel_open();
  }

  /// Requests not matching a path go to the site default. Path upstreams are never connected here.
  @Test
  void nonMatchingPathGoesToSiteDefault() {
    PathRouteConfig unreachable =
        PathRouteConfig.builder()
            .upstream(UpstreamConfig.builder().target("127.0.0.1:1").build())
            .build();
    ProxyConfig config =
        COMMON_CONFIG.toBuilder()
            .sites(
                Map.of(
                    "example.com",
                    SiteConfig.builder()
                        .response(ResponseConfig.builder().text("site default").build())
                        .protection(ProtectionConfig.builder().disable(true).build())
                        .paths(Map.of("/api/*", unreachable))
                        .build()))
            .build();
    steps = new Steps().given_initialized_proxy_with(config);
    steps
        .when_requesting("example.com", "/products")
        .then_expect_content("site default")
        .when_requesting("example.com", "/apix")
        .then_expect_content("site default")
        .then_channel_open();
  }

  /// The `502` the edge generates for an upstream it cannot connect carries the default HSTS
  /// policy, see [StrictTransportSecurityHandler]. The test channel's event loop cannot open the
  /// upstream connection, which fails the connect like an unreachable upstream.
  @Test
  void upstreamConnectFailureIs502WithHsts() {
    ProxyConfig config =
        COMMON_CONFIG.toBuilder()
            .sites(
                Map.of(
                    "example.com",
                    SiteConfig.builder()
                        .upstream(UpstreamConfig.builder().target("127.0.0.1:1").build())
                        .protection(ProtectionConfig.builder().disable(true).build())
                        .build()))
            .build();
    steps = new Steps().given_initialized_proxy_with(config);
    steps
        .when_requesting("example.com", "/")
        .then_the_response_status_is(HttpResponseStatus.BAD_GATEWAY)
        .then_the_response_header_values_are("Strict-Transport-Security", "max-age=31536000");
  }

  @Test
  void pathWithFixedResponse() {
    ProxyConfig config =
        COMMON_CONFIG.toBuilder()
            .sites(
                Map.of(
                    "example.com",
                    SiteConfig.builder()
                        .response(ResponseConfig.builder().text("site default").build())
                        .protection(ProtectionConfig.builder().disable(true).build())
                        .paths(
                            Map.of(
                                "/bo/*",
                                PathRouteConfig.builder()
                                    .response(
                                        ResponseConfig.builder()
                                            .status(404)
                                            .text("Not Found")
                                            .build())
                                    .build(),
                                "/bo",
                                PathRouteConfig.builder()
                                    .response(ResponseConfig.builder().text("exact").build())
                                    .build()))
                        .build()))
            .build();
    steps = new Steps().given_initialized_proxy_with(config);
    steps
        .when_requesting("example.com", "/bo/x")
        .then_the_response_status_is(HttpResponseStatus.NOT_FOUND)
        .then_expect_content("Not Found")
        .then_channel_open()
        .when_requesting("example.com", "/bo")
        .then_the_response_status_is(HttpResponseStatus.OK)
        .then_expect_content("exact")
        .then_channel_open()
        .when_requesting("example.com", "/books")
        .then_the_response_status_is(HttpResponseStatus.OK)
        .then_expect_content("site default")
        .then_channel_open()
        .when_requesting("example.com", "/products")
        .then_the_response_status_is(HttpResponseStatus.OK)
        .then_expect_content("site default")
        .then_channel_open();
  }

  @Test
  void pathResponseFromFile(@TempDir Path tempDir) throws IOException {
    Path pageFile = tempDir.resolve("blocked.html");
    Files.writeString(pageFile, "<html>from disk</html>");
    ProxyConfig config =
        COMMON_CONFIG.toBuilder()
            .sites(
                Map.of(
                    "example.com",
                    SiteConfig.builder()
                        .response(
                            ResponseConfig.builder()
                                .file("classpath:fallback/unavailable_page.html")
                                .build())
                        .protection(ProtectionConfig.builder().disable(true).build())
                        .paths(
                            Map.of(
                                "/blocked",
                                PathRouteConfig.builder()
                                    .response(
                                        ResponseConfig.builder()
                                            .status(403)
                                            .file(pageFile.toAbsolutePath().toString())
                                            .contentType("text/plain")
                                            .build())
                                    .build()))
                        .build()))
            .build();
    steps = new Steps().given_initialized_proxy_with(config);
    steps
        .when_requesting("example.com", "/blocked")
        .then_the_response_status_is(HttpResponseStatus.FORBIDDEN)
        .then_expect_content("<html>from disk</html>")
        .then_the_response_header_is(HttpHeaderNames.CONTENT_TYPE, "text/plain")
        .then_channel_open()
        .when_requesting("example.com", "/other")
        .then_the_response_status_is(HttpResponseStatus.OK)
        .then_expect_content("<html>down</html>")
        .then_the_response_header_is(
            HttpHeaderNames.CONTENT_TYPE, FallbackConfig.DEFAULT_CONTENT_TYPE)
        .then_channel_open();
  }

  /// A configured 503 response is sent as configured and not replaced by the fallback page.
  @Test
  void response503FromFileIsNotReplacedByFallback(@TempDir Path tempDir) throws IOException {
    Path pageFile = tempDir.resolve("maintenance.html");
    Files.writeString(pageFile, "<html>maintenance</html>");
    ResponseConfig maintenance =
        ResponseConfig.builder().status(503).file(pageFile.toUri().toString()).build();
    ProxyConfig config =
        COMMON_CONFIG.toBuilder()
            .sites(
                Map.of(
                    "example.com",
                    SiteConfig.builder()
                        .response(maintenance)
                        .protection(ProtectionConfig.builder().disable(true).build())
                        .paths(
                            Map.of(
                                "/path/*",
                                PathRouteConfig.builder()
                                    .response(maintenance.toBuilder().status(500).build())
                                    .build()))
                        .build()))
            .build();
    steps = new Steps().given_initialized_proxy_with(config);
    steps
        .when_requesting("example.com", "/")
        .then_the_response_status_is(HttpResponseStatus.SERVICE_UNAVAILABLE)
        .then_expect_content("<html>maintenance</html>")
        .then_the_response_header_is(
            HttpHeaderNames.CONTENT_TYPE, FallbackConfig.DEFAULT_CONTENT_TYPE)
        .when_requesting("example.com", "/path/x")
        .then_the_response_status_is(HttpResponseStatus.INTERNAL_SERVER_ERROR)
        .then_expect_content("<html>maintenance</html>")
        // an error status of a static response gets the policy like any other response
        .then_the_response_header_values_are("Strict-Transport-Security", "max-age=31536000");
  }

  @Test
  void pathResponseWithMissingFileFailsConstruction() {
    ProxyConfig config =
        COMMON_CONFIG.toBuilder()
            .sites(
                Map.of(
                    "example.com",
                    SiteConfig.builder()
                        .response(
                            ResponseConfig.builder().file("classpath:does/not/exist.html").build())
                        .build()))
            .build();
    assertThatThrownBy(() -> new Proxy(config, new RequestLogCapture()))
        .isInstanceOf(UncheckedIOException.class)
        .hasMessageContaining("Failed to read response file: classpath:does/not/exist.html");
  }

  @Test
  void pathResponseSetsCookie() {
    ProxyConfig config =
        COMMON_CONFIG.toBuilder()
            .sites(
                Map.of(
                    "example.com",
                    SiteConfig.builder()
                        .response(ResponseConfig.builder().text("site default").build())
                        .protection(ProtectionConfig.builder().disable(true).build())
                        .paths(
                            Map.of(
                                "/beta/on/*",
                                PathRouteConfig.builder()
                                    .response(
                                        ResponseConfig.builder()
                                            .location("/")
                                            .cookies(
                                                List.of(
                                                    SetCookieConfig.builder().name("beta").build()))
                                            .build())
                                    .build()))
                        .build()))
            .build();
    steps = new Steps().given_initialized_proxy_with(config);
    steps
        .when_requesting("example.com", "/beta/on/")
        .then_the_response_status_is(HttpResponseStatus.FOUND)
        .then_the_response_location_header_is("/")
        .then_the_response_header_is(
            HttpHeaderNames.SET_COOKIE, "beta=1; Path=/; Secure; HTTPOnly; SameSite=Lax")
        .then_channel_open()
        .when_requesting("example.com", "/products")
        .then_the_response_header_is(HttpHeaderNames.SET_COOKIE, null)
        .then_channel_open();
  }

  /// A configured static response carries the default HSTS policy once, like a forwarded one. A
  /// redirect only bare domain is the case HSTS exists for, see `encrypted-transport.md`.
  @Test
  void staticResponsesCarryOneHstsPolicy() {
    ProxyConfig config =
        COMMON_CONFIG.toBuilder()
            .sites(
                Map.of(
                    "example.com",
                    SiteConfig.builder()
                        .response(
                            ResponseConfig.builder().location("https://www.example.com/").build())
                        .protection(ProtectionConfig.builder().disable(true).build())
                        .paths(
                            Map.of(
                                "/text",
                                PathRouteConfig.builder()
                                    .response(ResponseConfig.builder().text("hello").build())
                                    .build()))
                        .build()))
            .build();
    steps = new Steps().given_initialized_proxy_with(config);
    steps
        .when_requesting("example.com", "/")
        .then_the_response_location_header_is("https://www.example.com/")
        .then_the_response_header_values_are("Strict-Transport-Security", "max-age=31536000")
        .when_requesting("example.com", "/text")
        .then_expect_content("hello")
        .then_the_response_header_values_are("Strict-Transport-Security", "max-age=31536000");
  }

  /// Responses the edge generates itself carry the default HSTS policy too, see
  /// [StrictTransportSecurityHandler]: the protection challenge, the answer to an unknown host and
  /// the redirect of an unserviced host. A client whose first response is the challenge learns
  /// the policy from it.
  @Test
  void edgeGeneratedResponsesCarryHsts() {
    steps
        .when_requesting("withprotection.com", "/")
        .then_the_response_status_is(HttpResponseStatus.FORBIDDEN)
        .then_the_response_header_values_are("Strict-Transport-Security", "max-age=31536000")
        .when_requesting("unknown.com", "anything")
        .then_the_response_status_is(HttpResponseStatus.BAD_REQUEST)
        .then_the_response_header_values_are("Strict-Transport-Security", "max-age=31536000")
        .when_requesting("unserviced-domain.com", "/")
        .then_the_response_status_is(HttpResponseStatus.TEMPORARY_REDIRECT)
        .then_the_response_header_values_are("Strict-Transport-Security", "max-age=31536000");
  }

  @AfterEach
  void finish() {
    steps.finish_and_check_for_leaks();
  }

  static class Steps extends ProxyConstructBDDTest.ExtendableSteps<Steps> {

    /// Half-closable like a socket channel, so a connection ending after an incomplete request
    /// lingers, see [LingeringClose]
    HalfClosableEmbeddedChannel ingressChannel;

    HttpResponse response;
    HttpRequest lastRequest;

    /// The client address of the next connection, `null` for none, as an embedded channel has
    InetSocketAddress clientAddress;

    List<ReferenceCounted> referenceCounted = new ArrayList<>();

    @Step
    Steps finish_and_check_for_leaks() {
      if (ingressChannel == null) {
        return this;
      }
      for (ReferenceCounted ref : referenceCounted) {
        assertThat(ref.refCnt())
            .describedAs("Reference released, type: " + ref.getClass().getSimpleName())
            .isEqualTo(0);
      }
      ingressChannel.finishAndReleaseAll();
      return this;
    }

    @Step
    Steps given_initialized_proxy_with(ProxyConfig proxyConfig) {
      given_the_configuration(proxyConfig);
      then_expect_initialized_without_exception();
      return this;
    }

    private void newChannelIfNeeded() {
      if (ingressChannel == null || !ingressChannel.isActive()) {
        ChannelInitializer<EmbeddedChannel> channelInitializer =
            new ChannelInitializer<>() {
              @Override
              protected void initChannel(EmbeddedChannel ch) throws Exception {
                ch.pipeline().addLast(TestTls.HANDLER);
                proxy.addHttpHandlers(ch.pipeline());
              }
            };
        InetSocketAddress client = clientAddress;
        EmbeddedChannel.Builder builder = EmbeddedChannel.builder().handlers(channelInitializer);
        ingressChannel =
            client == null
                ? new HalfClosableEmbeddedChannel(builder)
                : new HalfClosableEmbeddedChannel(builder) {
                  @Override
                  protected SocketAddress remoteAddress0() {
                    return client;
                  }
                };
      }
    }

    /// The next connection comes from `ip`, so the IP traits are looked up for it
    @Step
    Steps given_the_client_address(String ip) {
      clientAddress = new InetSocketAddress(InetAddress.ofLiteral(ip), 4711);
      return this;
    }

    @Step
    Steps when_requesting(String host, String uri) {
      return when_requesting_with_cookie(host, uri, null);
    }

    @Step
    Steps when_requesting_with_cookie(String host, String uri, String cookie) {
      return when_requesting_with_headers(
          host, uri, cookie == null ? Map.of() : Map.of(HttpHeaderNames.COOKIE.toString(), cookie));
    }

    @Step
    Steps when_requesting_with_headers(String host, String uri, Map<String, String> headers) {
      return when_requesting_with_method_and_headers(GET, host, uri, headers);
    }

    @Step
    Steps when_requesting_with_method(HttpMethod method, String host, String uri) {
      return when_requesting_with_method_and_headers(method, host, uri, Map.of());
    }

    @Step
    Steps when_requesting_with_method_and_headers(
        HttpMethod method, String host, String uri, Map<String, String> headers) {
      newChannelIfNeeded();
      DefaultHttpRequest req = new DefaultHttpRequest(HTTP_1_1, method, uri);
      if (host != null) {
        req.headers().set(HttpHeaderNames.HOST, host);
      }
      headers.forEach((name, value) -> req.headers().set(name, value));
      // unpooled: the reference count is checked at the end of the test. A released pooled
      // buffer may be handed out again meanwhile, also to a test running in another thread,
      // and would then look like a leak.
      HttpContent emptyChunk = new DefaultHttpContent(Unpooled.buffer(1));
      referenceCounted.add(emptyChunk);
      LastHttpContent emptyLastContent = new DefaultLastHttpContent(Unpooled.buffer(1));
      referenceCounted.add(emptyLastContent);
      lastRequest = req;
      ingressChannel.writeInbound(req, emptyChunk, emptyLastContent);
      Object msg = ingressChannel.readOutbound();
      assertThat(msg).isNotNull();
      assertThat(msg).isInstanceOf(FullHttpResponse.class);
      response = (HttpResponse) msg;
      return this;
    }

    /// Sends a request head with `Content-Length: contentLength` and the `parts` of its body, the
    /// last one as [LastHttpContent], and reads the response the head got
    @Step
    Steps when_sending_head(
        HttpMethod method, String host, String uri, int contentLength, String... parts) {
      newChannelIfNeeded();
      DefaultHttpRequest req = new DefaultHttpRequest(HTTP_1_1, method, uri);
      req.headers().set(HttpHeaderNames.HOST, host);
      req.headers().set(HttpHeaderNames.CONTENT_LENGTH, contentLength);
      lastRequest = req;
      ingressChannel.writeInbound(req);
      for (int i = 0; i < parts.length; i++) {
        when_sending_body(parts[i], i == parts.length - 1);
      }
      Object msg = ingressChannel.readOutbound();
      assertThat(msg).isInstanceOf(FullHttpResponse.class);
      response = (HttpResponse) msg;
      return this;
    }

    @Step
    Steps when_sending_body(String part) {
      return when_sending_body(part, false);
    }

    /// Sends a part of the request body, the last one as [LastHttpContent]
    @Step
    Steps when_sending_body(String part, boolean last) {
      ByteBuf buf = Unpooled.copiedBuffer(part, StandardCharsets.US_ASCII);
      HttpContent content = last ? new DefaultLastHttpContent(buf) : new DefaultHttpContent(buf);
      referenceCounted.add(content);
      ingressChannel.writeInbound(content);
      return this;
    }

    @Step
    Steps then_no_further_response() {
      assertThat((Object) ingressChannel.readOutbound()).isNull();
      return this;
    }

    /// The request log lines in order, each as `method path status`
    @Step
    Steps then_the_request_log_is(String... lines) {
      List<String> logged = new ArrayList<>();
      for (String text : requestLog.lines()) {
        try {
          JsonNode line = new ObjectMapper().readTree(text);
          logged.add(
              logField(line, "http.request.method")
                  + " "
                  + logField(line, "url.path")
                  + " "
                  + logField(line, "http.response.status_code"));
        } catch (IOException e) {
          throw new UncheckedIOException(e);
        }
      }
      assertThat(logged).containsExactly(lines);
      return this;
    }

    @Step
    Steps then_the_request_log_has_trace_id(String traceId, boolean expected) {
      assertThat(requestLog.lines()).isNotEmpty();
      assertThat(requestLog.lines().getLast().contains("\"trace_id\":\"" + traceId + "\""))
          .isEqualTo(expected);
      return this;
    }

    /// The known crawler the upstream got for the last request, `vendor/list`, `null` for none
    @Step
    Steps then_the_request_crawler_is(String crawler) {
      String vendor = lastRequest.headers().get(IpTraitsHandler.CRAWLER_VENDOR_HEADER);
      String list = lastRequest.headers().get(IpTraitsHandler.CRAWLER_LIST_HEADER);
      assertThat(vendor == null ? null : vendor + KnownCrawler.NAME_SEPARATOR + list)
          .isEqualTo(crawler);
      return this;
    }

    /// The known crawler, `vendor/list`, and the bypass reason in the request log line of the last
    /// request, `null` for an absent field; a crawler is logged with how it matched
    @Step
    Steps then_the_request_log_has_crawler_and_bypass(String crawler, String bypass) {
      JsonNode line;
      try {
        line = new ObjectMapper().readTree(requestLog.lines().getLast());
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      String vendor = logField(line, SensepitchLogFields.CRAWLER_VENDOR);
      String list = logField(line, SensepitchLogFields.CRAWLER_LIST);
      assertThat(vendor == null ? null : vendor + KnownCrawler.NAME_SEPARATOR + list)
          .isEqualTo(crawler);
      assertThat(logField(line, SensepitchLogFields.CRAWLER_MATCH))
          .as("how the crawler matched, logged with it")
          .matches(match -> (match != null) == (crawler != null));
      assertThat(logField(line, SensepitchLogFields.BYPASS)).isEqualTo(bypass);
      return this;
    }

    private static String logField(JsonNode line, String field) {
      JsonNode value = line.findValue(field);
      return value == null ? null : value.asText();
    }

    @Step
    Steps then_the_response_status_is(HttpResponseStatus expectedStatus) {
      assertThat(response.status().code()).isEqualTo(expectedStatus.code());
      return this;
    }

    @Step
    Steps then_the_response_location_header_is(String location) {
      assertThat(response.headers().get(HttpHeaderNames.LOCATION)).isEqualTo(location);
      return this;
    }

    @Step
    Steps then_expect_content(String expectedContent) {
      ByteBuf bb = ((HttpContent) response).content();
      String txt = bb.readString(bb.readableBytes(), StandardCharsets.US_ASCII);
      assertThat(txt).isEqualTo(expectedContent);
      return this;
    }

    @Step
    Steps then_the_response_header_is(CharSequence name, String value) {
      assertThat(response.headers().get(name)).isEqualTo(value);
      return this;
    }

    @Step
    Steps then_the_response_header_values_are(CharSequence name, String... values) {
      assertThat(response.headers().getAll(name)).containsExactly(values);
      return this;
    }

    @Step
    Steps then_channel_closed() {
      assertThat(ingressChannel.isActive()).isFalse();
      return this;
    }

    @Step
    Steps then_channel_open() {
      assertThat(ingressChannel.isActive()).isTrue();
      assertThat(ingressChannel.isOutputShutdown()).isFalse();
      return this;
    }

    /// The output is shut down after the answer to an incomplete request, the connection drops what
    /// the client still sends, see [LingeringClose]
    @Step
    Steps then_channel_lingers() {
      assertThat(ingressChannel.isActive()).isTrue();
      assertThat(ingressChannel.isOutputShutdown()).isTrue();
      return this;
    }
  }
}
