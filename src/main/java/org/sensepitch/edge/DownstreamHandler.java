package org.sensepitch.edge;

import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpStatusClass;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.FutureListener;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Set;

/// Sends a request upstream and forwards the response to the client. Informational responses (1xx)
/// are forwarded before the final response; only the `LastHttpContent` of that final response ends
/// the exchange and releases the upstream connection.
///
/// After a clean exchange the connection is released as reusable, so a pooling [Upstream] keeps it
/// for the next exchange, see [DefaultUpstream]: the request was forwarded completely and the
/// final response allows keep-alive. Every other end closes it. Hop-by-hop headers are removed in
/// both directions, see [#stripHopByHopHeaders], so a client's `Connection: close` does not end a
/// pooled connection.
///
/// The headers of the groups switched off in [UpstreamHeadersConfig] are removed from a copy of the
/// HTTP request that goes upstream, see [#upstreamRequest]. The request of the exchange keeps
/// them, so the request log still has their values.
///
/// A connection taken from a pool may have been closed by the upstream just as the request was
/// sent (RFC 9112, section 9.5). If it fails before any response arrived, and the request is
/// idempotent and has no body, it is sent once more on a new connection, see
/// [#retryOnNewConnection]; RFC 9110, section 9.2.2 allows this for idempotent requests only.
///
/// Every close of the upstream by the edge clears [#upstreamChannelFuture] first, so a close
/// reported afterwards by the [ForwardHandler] belongs to no active exchange and is ignored. A close
/// of the upstream connection of the active exchange came from the upstream: it is counted as
/// `closed_in_flight` and ends the exchange at once, see [#userEventTriggered].
///
/// @author Jens Wilke
public class DownstreamHandler extends ChannelDuplexHandler {

  private static final ProxyLogger LOG = ProxyLogger.get(DownstreamHandler.class);

  /// Methods whose request may be sent again after a connection failure, RFC 9110, section 9.2.2
  private static final Set<HttpMethod> IDEMPOTENT_METHODS =
      Set.of(
          HttpMethod.GET,
          HttpMethod.HEAD,
          HttpMethod.OPTIONS,
          HttpMethod.TRACE,
          HttpMethod.PUT,
          HttpMethod.DELETE);

  private final Upstream upstream;
  private final ProxyMetrics metrics;

  /// Not sent to the upstream, see [UpstreamHeadersConfig#removedHeaders()]
  private final List<String> removedHeaders;

  /// The upstream connection of the active exchange, `null` when no exchange is active. A listener
  /// compares it with the future it was added to, to tell whether its exchange is still active.
  private Future<Channel> upstreamChannelFuture;

  private Runnable flushTask;

  /// The response headers of the active exchange were written to the client, so an error can no
  /// longer be answered with an error response, see [#completeWithError]
  private boolean responseStarted;

  /// An informational response was written, its `LastHttpContent` follows, then the final response.
  /// Its last content ends neither the exchange nor [responseStarted].
  private boolean informationalResponse;

  /// The `LastHttpContent` of the HTTP request was written upstream, a condition for reusing the
  /// connection
  private boolean requestForwarded;

  /// The upstream allows keep-alive so far: no `101`, the final response is checked when it is
  /// written, see [#write]
  private boolean upstreamKeepAlive;

  /// The HTTP request of the active exchange while a retry on a new connection is still possible:
  /// idempotent, without a body, and no response arrived yet, see [#retryOnNewConnection].
  /// `null` otherwise.
  private HttpRequest retryableRequest;

  /// A handler that sends every header group, see [UpstreamHeadersConfig#DEFAULT]
  public DownstreamHandler(Upstream upstream, ProxyMetrics metrics) {
    this(upstream, metrics, List.of());
  }

  /// @param removedHeaders the headers not sent to the upstream, see
  ///   [UpstreamHeadersConfig#removedHeaders()]
  DownstreamHandler(Upstream upstream, ProxyMetrics metrics, List<String> removedHeaders) {
    this.upstream = upstream;
    this.metrics = metrics;
    this.removedHeaders = removedHeaders;
  }

  /// The headers this handler does not send to the upstream, for tests of the configuration
  List<String> removedHeaders() {
    return removedHeaders;
  }

  @Override
  public void channelRead(ChannelHandlerContext ctx, Object msg) {
    if (msg instanceof HttpRequest request) {
      if (refuseAnotherRequest(ctx, request)) {
        return;
      }
      RequestLoggingHandler requestLog = RequestLoggingHandler.find(ctx);
      if (requestLog != null) {
        requestLog.setUpstream(upstream);
      }
      responseStarted = false;
      informationalResponse = false;
      requestForwarded = false;
      upstreamKeepAlive = true;
      // decided on the request as the client sent it, before the hop-by-hop headers are removed
      boolean retryable = retryable(request);
      HttpRequest forwarded = upstreamRequest(ctx, request);
      retryableRequest = retryable ? forwarded : null;
      upstreamChannelFuture = upstream.connect(ctx);
      forwardRequest(ctx, forwarded);
    } else if (msg instanceof LastHttpContent) {
      // upstream might complete the response before the client sent the LastHttpContent request
      // e.g. for a get request that has no body
      if (upstreamChannelFuture == null) {
        ReferenceCountUtil.release(msg);
        return;
      }
      // The upstream channel might be still connecting.
      // Queue in all content we receive via the listener.
      upstreamChannelFuture.addListener(
          (FutureListener<Channel>)
              future -> {
                forwardLastContentAndFlush(ctx, future, (LastHttpContent) msg);
              });
    } else if (msg instanceof HttpContent) {
      if (upstreamChannelFuture == null) {
        ReferenceCountUtil.release(msg);
        return;
      }
      upstreamChannelFuture.addListener(
          (FutureListener<Channel>) future -> forwardContent(future, (HttpContent) msg));
    }
  }

  /// Called by the listener of the upstream connect, on the event loop of the client channel, see
  /// [Upstream#connect]. The listener of the write runs on the event loop of the upstream channel.
  /// [DefaultUpstream] opens it on the client's loop, so a failed exchange ends at once; an
  /// upstream on another loop hands the failure over to the client's loop.
  void forwardLastContentAndFlush(
      ChannelHandlerContext ctx, Future<Channel> future, LastHttpContent msg) {
    if (future.isSuccess()) {
      if (upstreamChannelFuture == future) {
        requestForwarded = true;
      }
      future
          .resultNow()
          .writeAndFlush(msg)
          .addListener(
              (ChannelFutureListener)
                  f -> {
                    if (!f.isSuccess()) {
                      Runnable fail =
                          () -> {
                            if (!retryOnNewConnection(ctx, future)) {
                              failExchange(
                                  ctx,
                                  future,
                                  f.cause(),
                                  RequestOutcome.UPSTREAM_WRITE_FAILED,
                                  HttpResponseStatus.valueOf(502, "Upstream write problem"));
                            }
                          };
                      if (ctx.executor().inEventLoop()) {
                        fail.run();
                      } else {
                        ctx.executor().execute(fail);
                      }
                    }
                  });
    } else {
      // upstream future listener is called within ingress event loop
      assert ctx.executor().inEventLoop();
      ReferenceCountUtil.release(msg);
      if (future.cause() instanceof Upstream.ConnectionLimitException) {
        failExchange(
            ctx,
            future,
            future.cause(),
            RequestOutcome.UPSTREAM_CONNECTION_LIMIT,
            HttpResponseStatus.valueOf(503, "Upstream connection limit"));
        return;
      }
      failExchange(
          ctx,
          future,
          future.cause(),
          RequestOutcome.UPSTREAM_CONNECT_FAILED,
          HttpResponseStatus.valueOf(502, "Upstream connection problem"));
    }
  }

  /// Ends the exchange of `exchangeUpstream` after an upstream failure that is reported
  /// asynchronously. The failure is ignored if the exchange is over already: the response was
  /// written completely, or another error ended it, e.g. a response timeout. Otherwise the report
  /// would change the request log of the next request on a keep-alive connection, or a second
  /// response would be sent.
  void failExchange(
      ChannelHandlerContext ctx,
      Future<Channel> exchangeUpstream,
      Throwable cause,
      RequestOutcome outcome,
      HttpResponseStatus status) {
    assert ctx.executor().inEventLoop() : "exchange state changed off the client's event loop";
    if (upstreamChannelFuture != exchangeUpstream) {
      LOG.trace(ctx.channel(), "upstream failure after the exchange ended: " + cause);
      return;
    }
    // no diagnostic line: the request log records the outcome and the cause
    RequestLoggingHandler requestLog = RequestLoggingHandler.find(ctx);
    if (requestLog != null) {
      requestLog.setException(cause);
    }
    RequestLoggingHandler.reportOutcome(ctx, outcome);
    completeWithError(ctx, status);
  }

  /// Forwards a part of the request body; after a failed connect it is dropped, the failure is
  /// answered when the last content arrives, see [#forwardRequest]. Called by the
  /// listener of the upstream connect, on the event loop of the client channel. Uses no state of
  /// this handler, so the upstream channel may run on another loop.
  void forwardContent(Future<Channel> future, HttpContent msg) {
    if (future.isSuccess()) {
      future.resultNow().write(msg);
    } else {
      ReferenceCountUtil.release(msg);
      // ignore, only react to an upstream connection problem after receiving LastHttpContent
    }
  }

  /// Refuses a request head that arrives while the exchange is active, which ends the exchange
  /// with [#completeWithError]: a 400 while waiting for the response, a close once it started. No
  /// pipelining, the HTTP codec delivers content only between a request and its last content, so
  /// a new request while the exchange is active is the only unexpected case. Counted as
  /// [ProxyMetrics.IngressErrorType#ANOTHER_REQUEST].
  ///
  /// @param ctx the context of this handler
  /// @return `false` if no exchange is active, then `request` is left alone; otherwise it is
  ///   released
  boolean refuseAnotherRequest(ChannelHandlerContext ctx, HttpRequest request) {
    if (upstreamChannelFuture == null) {
      return false;
    }
    String phase = exchangePhase();
    LOG.incrementAndWarnOnce(
        metrics.ingressErrorCounter,
        new String[] {
          ProxyMetrics.ingress(ctx), phase, ProxyMetrics.IngressErrorType.ANOTHER_REQUEST.label
        },
        ctx.channel(),
        "another request is unexpected, phase=" + phase);
    ReferenceCountUtil.release(request);
    completeWithError(
        ctx,
        new HttpResponseStatus(
            HttpResponseStatus.BAD_REQUEST.code(), "another request is unexpected"));
    return true;
  }

  /// Ends the active exchange after an error and closes the client connection, in stages while the
  /// request is not complete, see [LingeringClose] and [IngressTimeoutHandler]. The upstream
  /// connection is dropped, so it sends nothing more to the client. If the response has not
  /// started, the client gets an error response with `status`. If it has started, the headers and
  /// maybe a part of the body are out, and a second response would corrupt the stream, so the
  /// connection is closed without one: the client sees a truncated response, which it can tell
  /// from a complete one by the content length or the missing last chunk.
  void completeWithError(ChannelHandlerContext ctx, HttpResponseStatus status) {
    assert ctx.executor().inEventLoop() : "exchange state changed off the client's event loop";
    dropUpstream(false);
    if (responseStarted) {
      responseStarted = false;
      ctx.channel().close();
      return;
    }
    FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status);
    response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
    ctx.writeAndFlush(response).addListener(LingeringClose.CLOSE);
  }

  /// Ends the use of the upstream of the active exchange and releases it. The reference is cleared
  /// before the release, so the [ForwardHandler] report of a close, which may arrive at once since
  /// both channels share an event loop, belongs to no exchange, see [#userEventTriggered].
  ///
  /// @param reusable the exchange ended cleanly, see the class doc; `false` closes the connection
  private void dropUpstream(boolean reusable) {
    Future<Channel> exchangeUpstream = upstreamChannelFuture;
    if (exchangeUpstream != null) {
      upstreamChannelFuture = null;
      retryableRequest = null;
      releaseUpstream(exchangeUpstream, reusable);
    }
  }

  /// Releases the upstream connection of an exchange once it is established; one that is still
  /// connecting is closed when the connect completes, nobody takes it
  private void releaseUpstream(Future<Channel> exchangeUpstream, boolean reusable) {
    exchangeUpstream.addListener(
        (FutureListener<Channel>)
            future -> {
              if (future.isSuccess()) {
                upstream.release(future.resultNow(), reusable);
              }
            });
  }

  /// Whether the HTTP request may be sent once more after its reused connection failed: an
  /// idempotent method (RFC 9110, section 9.2.2) and no body. A message with content is excluded,
  /// its buffer is released by the first write.
  private static boolean retryable(HttpRequest request) {
    return IDEMPOTENT_METHODS.contains(request.method())
        && !(request instanceof HttpContent)
        && !HttpUtil.isTransferEncodingChunked(request)
        && HttpUtil.getContentLength(request, 0) == 0;
  }

  /// Sends the HTTP request of the active exchange once more on a new connection, if its upstream
  /// connection `failed` was taken from a pool and the request is retryable, see the class doc.
  /// The new connection is never retried, it is not [Upstream#reused].
  ///
  /// @return `true` if the request was sent again, the failure then ends nothing
  private boolean retryOnNewConnection(ChannelHandlerContext ctx, Future<Channel> failed) {
    HttpRequest request = retryableRequest;
    // every caller passes a connected future
    if (request == null
        || upstreamChannelFuture != failed
        || !upstream.reused(failed.resultNow())) {
      return false;
    }
    retryableRequest = null;
    requestForwarded = false;
    metrics.upstreamPoolRequestsRetried.labelValues(ProxyMetrics.upstreamLabel(upstream)).inc();
    // replaced before the old connection is closed, so its close belongs to no exchange
    upstreamChannelFuture = upstream.connectNew(ctx);
    upstream.release(failed.resultNow(), false);
    Future<Channel> retry = upstreamChannelFuture;
    retry.addListener(
        (FutureListener<Channel>)
            future -> {
              if (future.isSuccess()) {
                future.resultNow().write(request);
              }
              forwardLastContentAndFlush(ctx, future, LastHttpContent.EMPTY_LAST_CONTENT);
            });
    return true;
  }

  /// The HTTP request as it goes upstream: without the hop-by-hop headers, with the proxy headers,
  /// both changed on `request` itself, as the request log has seen them so far. Without the
  /// [#removedHeaders], which only a copy loses, so the request log keeps their values. A
  /// [FullHttpRequest] passes its content on to the copy, the copy is then the one to release.
  private HttpRequest upstreamRequest(ChannelHandlerContext ctx, HttpRequest request) {
    stripHopByHopHeaders(request.headers());
    addProxyHeaders(ctx, request);
    if (removedHeaders.isEmpty()) {
      return request;
    }
    HttpRequest copy =
        request instanceof FullHttpRequest full
            ? full.replace(full.content())
            : new DefaultHttpRequest(
                request.protocolVersion(),
                request.method(),
                request.uri(),
                request.headers().copy());
    removedHeaders.forEach(copy.headers()::remove);
    return copy;
  }

  /// Send the HTTP request, which may include content, upstream. For a request with a body the
  /// client's reads are off while the upstream connects, so the body does not pile up in memory.
  /// The connect turns them on again, also when it fails: the body is then read and dropped, see
  /// [#forwardContent], and the failure is answered after the last content, see
  /// [#forwardLastContentAndFlush], so the client gets the 502 or 503 without unread data.
  /// The receive timeouts of [IngressTimeoutHandler] bound a client that sends no more.
  void forwardRequest(ChannelHandlerContext ctx, HttpRequest request) {
    boolean contentExpected =
        (HttpUtil.isContentLengthSet(request) || HttpUtil.isTransferEncodingChunked(request))
            && !(request instanceof FullHttpRequest);
    // the wait for the connect does not count against the client's minimum body rate; the pause
    // ends when the connect completes, also when it fails: the rate applies to the rest of the body
    boolean pausedForConnect = contentExpected && !upstreamChannelFuture.isDone();
    if (contentExpected) {
      // turn off reading until the upstream connection is established to avoid overflowing
      ctx.channel().config().setAutoRead(false);
    }
    if (pausedForConnect) {
      IngressTimeoutHandler.receivePaused(ctx.channel(), true);
    }
    upstreamChannelFuture.addListener(
        (FutureListener<Channel>)
            future -> {
              assert ctx.executor().inEventLoop();
              if (pausedForConnect) {
                IngressTimeoutHandler.receivePaused(ctx.channel(), false);
              }
              if (future.isSuccess()) {
                future.resultNow().write(request);
              } else {
                ReferenceCountUtil.release(request);
                // answered after the LastHttpContent, which needs the reads on
              }
              if (contentExpected) {
                ctx.channel().config().setAutoRead(true);
              }
            });
  }

  /// Add standard minimal proxy request headers. We don't need to set X-Forwarded-Host, because
  /// this is already set in the Host header, also for https and SNI. We also don't include code
  /// here the support non-standard ports. If additional headers are needed, another handler can be
  /// added depending on configuration.
  private static void addProxyHeaders(ChannelHandlerContext ctx, HttpRequest request) {
    if (ClientConnection.remoteAddress(ctx.channel()) instanceof InetSocketAddress addr) {
      request.headers().set("X-Forwarded-For", addr.getAddress().getHostAddress());
    }
    request.headers().set("X-Forwarded-Proto", "https");
  }

  /// Throttle reading, if the upstream is connected. If buffer is full send flush. If upstream is
  /// null, it means we received the last content, so no more flush is needed.
  @Override
  public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
    if (upstreamChannelFuture == null || !upstreamChannelFuture.isSuccess()) {
      return;
    }
    if (ctx.channel().isWritable()) {
      upstreamChannelFuture.resultNow().config().setAutoRead(true);
      return;
    }
    upstreamChannelFuture.resultNow().config().setAutoRead(false);
    if (flushTask == null) {
      flushTask =
          () ->
              ctx.channel()
                  .writeAndFlush(Unpooled.EMPTY_BUFFER)
                  .addListener(
                      (ChannelFutureListener)
                          future -> {
                            if (future.isSuccess() && ctx.channel().isActive()) {
                              if (!ctx.channel().isWritable()) {
                                ctx.executor().execute(flushTask);
                              }
                            }
                          });
    }
    ctx.executor().execute(flushTask);
  }

  /// When the client connection closes during an exchange, the upstream connection is closed at
  /// once, also while it is still connecting: nobody takes the rest of the response, and a
  /// connection in the middle of a response cannot go back to a pool. Without this, the end of the response would never reach
  /// [#write], since Netty removes the handlers of a closed channel, and the upstream connection
  /// would stay open until the upstream closes it.
  ///
  /// A client that closes during an exchange is no fault of ours and gets no diagnostic line: the
  /// request log records the request as [RequestOutcome#CLIENT_ABORTED], and
  /// `ingressRequestsAborted` counts it, see [ProxyLogger] "Levels".
  @Override
  public void channelInactive(ChannelHandlerContext ctx) throws Exception {
    if (upstreamChannelFuture != null) {
      dropUpstream(false);
    }
    super.channelInactive(ctx);
  }

  /// Phase of the exchange for the log of an unexpected request, named like the phases of the
  /// [ExceptionHandler]. Never `upload`: the HTTP codec delivers a new request only after the last
  /// content of the previous one.
  private String exchangePhase() {
    return responseStarted ? "responding" : "waiting";
  }

  /// Remove upstream reference when the exchange is complete. The upstream channel is released, so
  /// we need to ensure that we don't have it anymore for throttling. Throttling can only occur in
  /// response to a write, so we are sure that there is no pending throttling.
  ///
  /// @see #channelWritabilityChanged(ChannelHandlerContext)
  @Override
  public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise)
      throws Exception {
    if (msg instanceof HttpResponse response) {
      HttpHeaders headers = response.headers();
      if (upstreamChannelFuture != null) {
        // a response arrived, sending the request again could repeat it
        retryableRequest = null;
        if (response.status().code() == HttpResponseStatus.SWITCHING_PROTOCOLS.code()
            || response.status().codeClass() != HttpStatusClass.INFORMATIONAL
                && !HttpUtil.isKeepAlive(response)) {
          upstreamKeepAlive = false;
        }
      }
      // before the StrictTransportSecurityHandler, so a hop-by-hop policy gets the default
      stripHopByHopHeaders(headers);
      informationalResponse = response.status().codeClass() == HttpStatusClass.INFORMATIONAL;
      if (!informationalResponse) {
        responseStarted = true;
        // with an upstream attached the head is its response; an error response of the
        // ExceptionHandler passes here too, but only after the upstream was dropped
        if (upstreamChannelFuture != null) {
          RequestLoggingHandler.reportResponseSource(
              ctx, upstream.target() != null ? ResponseSource.UPSTREAM : ResponseSource.STATIC);
        }
      }
    }
    if (msg instanceof LastHttpContent) {
      boolean informational = informationalResponse;
      informationalResponse = false;
      if (!informational) {
        // the reference is cleared here to ensure no more throttling is done
        dropUpstream(requestForwarded && upstreamKeepAlive);
        responseStarted = false;
      }
    }
    super.write(ctx, msg, promise);
  }

  /// Removes the hop-by-hop headers (RFC 9110, section 7.6.1), of a response before it goes to the
  /// client and of an HTTP request before it goes upstream: the options of one connection do not
  /// apply to the other, e.g. a client's `Connection: close` must not end a pooled upstream
  /// connection. Transfer-Encoding stays so the HTTP codec of the other side can frame the decoded
  /// content as chunks.
  ///
  /// A `Connection` option that names `Content-Length`, `Transfer-Encoding` or `Host` is ignored:
  /// a sender must not list them (RFC 9110, section 7.6.1), and the content is forwarded either
  /// way: without its framing the other side cannot tell where the body ends, a pooled upstream
  /// connection reads it as a request of its own.
  static void stripHopByHopHeaders(HttpHeaders headers) {
    // Read all Connection fields before removing any: Connection can name itself or another field.
    for (String connection : headers.getAll(HttpHeaderNames.CONNECTION)) {
      for (String option : connection.split(",")) {
        String name = option.trim();
        if (!name.isEmpty() && !isKeptConnectionOption(name)) {
          headers.remove(name);
        }
      }
    }
    headers.remove(HttpHeaderNames.CONNECTION);
    headers.remove(LegacyHeaderNames.KEEP_ALIVE);
    headers.remove(LegacyHeaderNames.PROXY_CONNECTION);
    headers.remove(HttpHeaderNames.TE);
    headers.remove(HttpHeaderNames.TRAILER);
    headers.remove(HttpHeaderNames.UPGRADE);
  }

  /// Whether a header named as a `Connection` option frames the message or names its target, so it
  /// is kept, see [#stripHopByHopHeaders]
  private static boolean isKeptConnectionOption(String name) {
    return HttpHeaderNames.CONTENT_LENGTH.contentEqualsIgnoreCase(name)
        || HttpHeaderNames.TRANSFER_ENCODING.contentEqualsIgnoreCase(name)
        || HttpHeaderNames.HOST.contentEqualsIgnoreCase(name);
  }

  /// Drops the upstream of the active exchange, the [ExceptionHandler] further down ends it. An
  /// exception of a reused upstream connection before the response, e.g. a reset, sends a
  /// retryable request once more instead, see [#retryOnNewConnection].
  @Override
  public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
    if (cause instanceof ForwardHandler.UpstreamException
        && retryOnNewConnection(ctx, upstreamChannelFuture)) {
      return;
    }
    dropUpstream(false);
    super.exceptionCaught(ctx, cause);
  }

  /// Ends the exchange when its upstream closed the connection before the response was complete:
  /// a `502` if the response has not started, else the client connection is closed, see
  /// [#completeWithError]. A close of an upstream the edge dropped itself, or of an exchange that
  /// is over, is ignored, see the class doc. The close is a request level event of the upstream,
  /// counted in [ProxyMetrics#upstreamErrorCounter] and recorded as
  /// [RequestOutcome#UPSTREAM_CLOSED]; no diagnostic line, see [ProxyLogger] "Levels".
  @Override
  public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
    if (!(evt instanceof ForwardHandler.UpstreamClosed closed)) {
      super.userEventTriggered(ctx, evt);
      return;
    }
    if (upstreamChannelFuture == null
        || !upstreamChannelFuture.isSuccess()
        || upstreamChannelFuture.resultNow() != closed.upstream()) {
      return;
    }
    if (retryOnNewConnection(ctx, upstreamChannelFuture)) {
      return;
    }
    metrics
        .upstreamErrorCounter
        .labelValues(
            ProxyMetrics.upstreamLabel(upstream),
            ProxyMetrics.UpstreamErrorType.CLOSED_IN_FLIGHT.label)
        .inc();
    RequestLoggingHandler.reportOutcome(ctx, RequestOutcome.UPSTREAM_CLOSED);
    completeWithError(ctx, HttpResponseStatus.valueOf(502, "Upstream closed"));
  }
}
