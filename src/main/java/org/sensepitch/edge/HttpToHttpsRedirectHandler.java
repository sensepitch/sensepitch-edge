package org.sensepitch.edge;

import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import org.sensepitch.edge.ProxyMetrics.PlainHttpOutcome;

/// Answers every request on the plain HTTP listener with a permanent redirect (308) to the same
/// resource on HTTPS. The redirect target is `https://<host>[:<httpsPort>]<path[?query]>`; the
/// host is the client `Host` header normalized like [SanitizeHostHandler#normalizeHost] (port and
/// trailing dot removed, lower case). The port is omitted when it is `443`. [Proxy] passes
/// [ListenConfig#effectiveRedirectHttpsPort()], the port the clients reach, which differs from the
/// listener's own port behind a port mapping.
///
/// Only a host the edge serves is redirected, matched against the known hosts like
/// [SanitizeHostHandler] does; an unknown host is rejected with `400 Bad Request`, as on the TLS
/// side. A request without a usable host is rejected the same way, see RFC 9112, section 3.2.
/// Every response sets `Connection: close` and the connection is closed after it was flushed: the
/// redirect is the only exchange on a plain HTTP connection. A request that announces a body, or
/// whose head could not be decoded, is answered before the client sent all of it, so its
/// connection is closed in stages, see [LingeringClose].
///
/// The requests are not written to the request log, only counted by outcome in
/// [ProxyMetrics#plainHttpRequestCounter], see `doc/design/encrypted-transport.md`.
///
/// @author Jens Wilke
public class HttpToHttpsRedirectHandler extends SimpleChannelInboundHandler<HttpRequest> {

  private static final int STANDARD_HTTPS_PORT = 443;
  private final int httpsPort;
  private final Supplier<Set<String>> knownHosts;
  private final ProxyMetrics metrics;
  private final LingeringClose.Settings linger;

  /// @param httpsPort the HTTPS port in the redirect target
  /// @param knownHosts supplies the current known hosts, read per request so a reload applies,
  ///   see [SanitizeHostHandler#filterKnownHosts]
  /// @param connection the bounds of the staged close, see [LingeringClose]
  public HttpToHttpsRedirectHandler(
      int httpsPort,
      Supplier<Set<String>> knownHosts,
      ProxyMetrics metrics,
      ConnectionConfig connection) {
    this.httpsPort = httpsPort;
    this.knownHosts = knownHosts;
    this.metrics = metrics;
    linger = LingeringClose.Settings.of(connection, metrics);
  }

  @Override
  protected void channelRead0(ChannelHandlerContext ctx, HttpRequest request) {
    List<String> hosts = request.headers().getAll(HttpHeaderNames.HOST);
    String host = hosts.size() == 1 ? SanitizeHostHandler.normalizeHost(hosts.getFirst()) : null;
    if (host == null || !request.decoderResult().isSuccess()) {
      reject(ctx, request, PlainHttpOutcome.BAD_REQUEST);
      return;
    }
    if (SanitizeHostHandler.matchingHost(knownHosts.get(), host) == null) {
      reject(ctx, request, PlainHttpOutcome.UNKNOWN_HOST);
      return;
    }
    URI authority = redirectAuthority(host);
    if (authority == null) {
      reject(ctx, request, PlainHttpOutcome.BAD_REQUEST);
      return;
    }
    metrics.countPlainHttpRequest(PlainHttpOutcome.REDIRECT);
    FullHttpResponse response =
        new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.PERMANENT_REDIRECT);
    response.headers().set(HttpHeaderNames.LOCATION, location(authority, request.uri()));
    writeAndClose(ctx, request, response);
  }

  /// Answers `400 Bad Request` and counts the outcome
  private void reject(ChannelHandlerContext ctx, HttpRequest request, PlainHttpOutcome outcome) {
    metrics.countPlainHttpRequest(outcome);
    writeAndClose(
        ctx,
        request,
        new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.BAD_REQUEST));
  }

  /// Builds a server authority only from a valid host and the configured HTTPS port.
  private URI redirectAuthority(String host) {
    try {
      int port = httpsPort == STANDARD_HTTPS_PORT ? -1 : httpsPort;
      URI authority = new URI("https", null, host, port, null, null, null);
      return host.equals(authority.getHost()) ? authority : null;
    } catch (URISyntaxException e) {
      return null;
    }
  }

  /// Sends the response and closes the connection once it was flushed: at once when `request` is
  /// complete with its head, in stages when the client may still be sending a body or the rest of
  /// a head the codec could not decode, see [LingeringClose].
  private void writeAndClose(
      ChannelHandlerContext ctx, HttpRequest request, FullHttpResponse response) {
    response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
    ChannelFuture written = ctx.writeAndFlush(response);
    if (IngressTimeoutHandler.hasBody(request) || !request.decoderResult().isSuccess()) {
      LingeringClose.closeAfter(written, linger);
    } else {
      written.addListener(ChannelFutureListener.CLOSE);
    }
  }

  /// The redirect target for the normalized host and the raw request target.
  private String location(URI authority, String requestTarget) {
    return authority + pathAndQuery(requestTarget);
  }

  /// The raw path and query of a request target in origin or absolute form, for a redirect that
  /// keeps them; `/` for a target without a path that starts with `/`, e.g. `*`, or one
  /// [URI#create] rejects. The host of an absolute-form target is never returned, and an origin
  /// form `//host/x` is read as a path, so the caller's host stays the redirect target.
  static String pathAndQuery(String requestTarget) {
    String path = "/";
    try {
      URI uri =
          URI.create(
              requestTarget.startsWith("/") ? "https://localhost" + requestTarget : requestTarget);
      String rawPath = uri.getRawPath();
      String rawQuery = uri.getRawQuery();
      if (rawPath != null && rawPath.startsWith("/")) {
        path = rawPath;
      }
      if (rawQuery != null) {
        path = path + "?" + rawQuery;
      }
    } catch (IllegalArgumentException invalidUri) {
      // Netty accepts some request targets that URI.create rejects, e.g. a bad percent escape
    }
    return path;
  }
}
