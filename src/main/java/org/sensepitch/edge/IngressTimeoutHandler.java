package org.sensepitch.edge;

import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelException;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpStatusClass;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.ssl.SslHandshakeCompletionEvent;
import io.netty.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/// Watches the HTTP request and the response pass through and implements the timeouts of the
/// client connection: receiving the HTTP request, waiting for the response, sending it. There is
/// only one timeout active at a point in time. The response timeout is actually a timeout for our
/// upstream. Once the upstream starts responding the handler switches to the send timeout. The
/// send timeout triggers when no write completes any more, which covers upstream and receiver
/// stalls.
///
/// Every timeout is counted in [ProxyMetrics#ingressTimeoutCounter] with the phase it ended:
/// - [#RECEIVE_HANDSHAKE] the TLS handshake was not complete when the receive timeout passed; the
///   connection is closed without a response, there is no TLS session to send an HTTP answer
/// - [#RECEIVE_HEAD] waiting for the head of the HTTP request and receiving it, from the connection
///   or from the end of the previous response; there is no separate head timeout. A connection
///   with TLS established gets a 408, also when the client has sent no byte of a request yet
/// - [#RECEIVE_BODY_IDLE] the body stalled for the receive timeout
/// - [#RECEIVE_BODY_TOTAL] the body was not complete after `receiveBodyTimeoutSeconds`
/// - [#RECEIVE_AFTER_SEND] the rest of the body after an early response stalled
/// - [#SEND_BODY_IDLE] no write completed for the send timeout
///
/// It also manages keep-alive, in place of Netty's `HttpServerKeepAliveHandler`, because the
/// keep-alive decision and the idle receive timeout depend on each other. The connection is kept
/// open after a response only if all of these hold, otherwise the response gets `Connection: close`
/// and the connection is closed after it:
/// - the request allows it: HTTP/1.1 without `Connection: close`, or HTTP/1.0 with
///   `Connection: keep-alive`
/// - a request with a body (`Content-Length` above 0, or chunked) was received completely before
///   the response started. A response that starts while the client is still sending the body,
///   e.g. an early 413 of the upstream, leaves the rest of the body unread; not reusing the
///   connection is the simple way to stay in sync with the client. A request without a body is
///   complete with its head: handlers that answer on the head, e.g. a fixed response, write
///   before the codec passes on the empty `LastHttpContent` that follows.
/// - the proxy is not shutting down, see [#userEventTriggered]
/// - the response allows it: no `Connection: close`, and its end is defined by the message itself
///   (`Content-Length`, chunked, `multipart`, or 204), the same rule as Netty 4.2's
///   `HttpServerKeepAliveHandler`
///
/// After such an early response the connection is closed only when the rest of the body was read,
/// or when the client sends nothing for the receive timeout, counted with [#RECEIVE_AFTER_SEND].
/// Closing a socket with unread received data makes the TCP stack send a reset, which may discard
/// the response at the client before it was read (what NGINX's `lingering_close` avoids).
///
/// The idle receive timeout is moved by every part of the request, so it does not bound a body
/// that is sent slowly. For a request with a body the current timer is capped by a fixed deadline,
/// `receiveBodyTimeoutSeconds` from the complete head (see [ConnectionConfig]). When the body
/// is not complete by then and no final response has started, the client gets a 408 and the
/// connection is closed, counted with [#RECEIVE_BODY_TOTAL]. When both are due at once, the idle
/// timeout wins.
/// A response, including an early one, ends it: from then on the timeouts of the response apply.
///
/// With a [DownstreamHandler] in the pipeline, a 408 is its [DownstreamHandler#completeWithError]:
/// the upstream, which may already have the head and a part of the body, is dropped before the 408
/// is written, so a response it sends while the write is pending, e.g. to a slow client, cannot
/// follow the 408 on the wire. The 408 then passes this handler like any response, so a client
/// that does not read it is closed after the send timeout, counted with [#SEND_BODY_IDLE]; the
/// outcome stays the 408's. Without a [DownstreamHandler], which `SiteSelector` adds per request,
/// e.g. while a new connection waits for its first request, the 408 is written from here.
///
/// A connection has at most one scheduled timer task at a time, due at the nearest event. A
/// received part only records its time; when the task runs early, it schedules itself again for
/// the remaining delay, so a fast stream of parts costs no scheduling.
///
/// Informational responses (1xx, e.g. `100 Continue`) pass through, the final response follows.
/// HTTP pipelining is not supported, [DownstreamHandler] rejects a request during an exchange.
///
/// Place it after the HTTP codec, and after handlers that may answer a request themselves, so it
/// sees every response.
///
/// @author Jens Wilke
public final class IngressTimeoutHandler extends ChannelDuplexHandler {

  private static final ProxyLogger LOG = ProxyLogger.get(IngressTimeoutHandler.class);

  /// Content type prefix of a multipart response, which delimits its own end
  private static final String MULTIPART_PREFIX = "multipart";

  private static final Consumer<Channel> IGNORE_SHUTDOWN = channel -> {};

  // phase values of the timeout counter, see the class doc
  static final String RECEIVE_HANDSHAKE = "receive_handshake";
  static final String RECEIVE_HEAD = "receive_head";
  static final String RECEIVE_BODY_IDLE = "receive_body_idle";
  static final String RECEIVE_BODY_TOTAL = "receive_body_total";
  static final String RECEIVE_AFTER_SEND = "receive_after_send";
  static final String SEND_BODY_IDLE = "send_body_idle";

  private final ConnectionConfig config;
  private final Consumer<Channel> shutdownDelivered;
  private boolean responding = false;
  private TimeoutTask task;

  private final ProxyMetrics proxyMetrics;

  /// The connection stays open after the current response, decided when the response starts
  private boolean keepAlive;

  /// The current request allows keep-alive, see [HttpUtil#isKeepAlive]
  private boolean requestKeepAlive;

  /// The client is still sending the body of the request, see the class doc
  private boolean receiving;

  /// The response ended before the request body, the connection is closed after the body, see
  /// the class doc
  private boolean closeAfterRequest;

  /// The response being written is informational (1xx), the final response follows. Set by every
  /// response head, so a 1xx without its `LastHttpContent` cannot hide the final response
  private boolean informational;

  /// No exchange in progress: before the first HTTP request, and after a response on a
  /// keep-alive connection
  private boolean idle = true;

  /// The proxy shuts down, the connection closes after the current response
  private boolean closing;

  /// The TLS handshake succeeded, so a timeout can be answered with a 408
  private boolean tlsEstablished;

  public IngressTimeoutHandler(ConnectionConfig config, ProxyMetrics proxyMetrics) {
    this(config, proxyMetrics, IGNORE_SHUTDOWN);
  }

  /// @param shutdownDelivered fired on the connection's event loop when the shutdown drain
  ///   reached it, after `closing` was set. A test uses this to let an upstream answer only once
  ///   the response will carry `Connection: close`.
  IngressTimeoutHandler(
      ConnectionConfig config, ProxyMetrics proxyMetrics, Consumer<Channel> shutdownDelivered) {
    this.config = config;
    this.proxyMetrics = proxyMetrics;
    this.shutdownDelivered = shutdownDelivered;
  }

  @Override
  public void handlerAdded(ChannelHandlerContext ctx) throws Exception {
    initialize(ctx);
    super.handlerAdded(ctx);
  }

  @Override
  public void channelActive(ChannelHandlerContext ctx) throws Exception {
    initialize(ctx);
    super.channelActive(ctx);
  }

  @Override
  public void channelRegistered(ChannelHandlerContext ctx) throws Exception {
    initialize(ctx);
    super.channelRegistered(ctx);
  }

  private void initialize(ChannelHandlerContext ctx) throws Exception {
    if (task != null) {
      return;
    }
    task =
        new TimeoutTask(ctx, config.receiveTimeoutSeconds()) {
          @Override
          public void fire() {
            if (!tlsEstablished) {
              proxyMetrics.countTimeout(ctx, RECEIVE_HANDSHAKE);
              ctx.close();
              return;
            }
            answerRequestTimeout(ctx, receiveIdlePhase());
          }
        };
  }

  /// The phase of the idle receive timeout, which runs on from the wait for the head into the
  /// body: the body has its own phase once the head announced one
  private String receiveIdlePhase() {
    return receiving ? RECEIVE_BODY_IDLE : RECEIVE_HEAD;
  }

  /// Counts a receive timeout of the phase, then answers 408 and closes the connection. Used by
  /// the timeouts that end an exchange whose HTTP request the client did not send in time. With a
  /// [DownstreamHandler] in the pipeline the 408 is its [DownstreamHandler#completeWithError], see
  /// the class doc.
  private void answerRequestTimeout(ChannelHandlerContext ctx, String phase) {
    proxyMetrics.countTimeout(ctx, phase);
    RequestLoggingHandler.reportOutcome(ctx, RequestOutcome.REQUEST_TIMEOUT);
    ChannelHandlerContext exchange = ctx.pipeline().context(DownstreamHandler.class);
    if (exchange != null) {
      // drops the upstream before the 408 is written, so no upstream response can follow it
      ((DownstreamHandler) exchange.handler())
          .completeWithError(exchange, HttpResponseStatus.REQUEST_TIMEOUT);
      return;
    }
    FullHttpResponse response =
        new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.REQUEST_TIMEOUT);
    response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
    ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
  }

  @Override
  public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
    task.cancel();
    super.handlerRemoved(ctx);
  }

  @Override
  public void channelInactive(ChannelHandlerContext ctx) throws Exception {
    task.cancel();
    super.channelInactive(ctx);
  }

  /// Notes a successful TLS handshake, see [#RECEIVE_HANDSHAKE]. On shutdown an idle connection is
  /// closed at once, a busy one after its response, see [TrackIngressConnectionsHandler#drain()]
  @Override
  public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
    if (evt instanceof SslHandshakeCompletionEvent completion && completion.isSuccess()) {
      tlsEstablished = true;
    }
    if (evt != TrackIngressConnectionsHandler.ShutdownEvent.SHUTDOWN) {
      super.userEventTriggered(ctx, evt);
      return;
    }
    closing = true;
    shutdownDelivered.accept(ctx.channel());
    if (idle) {
      ctx.close();
    }
  }

  @Override
  public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
    if (msg instanceof HttpRequest request) {
      idle = false;
      responding = false;
      receiving = hasBody(request);
      requestKeepAlive = HttpUtil.isKeepAlive(request);
      if (receiving && config.receiveBodyTimeoutSeconds() > 0) {
        task.cap(
            config.receiveBodyTimeoutSeconds(),
            () -> answerRequestTimeout(ctx, RECEIVE_BODY_TOTAL));
      }
    }
    if (msg instanceof LastHttpContent) {
      receiving = false;
      if (closeAfterRequest) {
        // DownstreamHandler drops the rest of the body of an ended exchange
        super.channelRead(ctx, msg);
        ctx.close();
        return;
      }
    }
    if (!responding && msg instanceof LastHttpContent) {
      task.cancel();
      task =
          new TimeoutTask(ctx, config.httpResponseTimeoutSeconds()) {
            @Override
            public void fire() {
              RequestLoggingHandler.reportOutcome(ctx, RequestOutcome.UPSTREAM_TIMEOUT);
              // The exception closes the upstream; ExceptionHandler sends and logs the 504.
              ctx.fireExceptionCaught(new UpstreamResponseTimeoutException());
            }
          };
    } else {
      task.touch();
    }
    super.channelRead(ctx, msg);
  }

  @Override
  public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise)
      throws Exception {
    if (msg instanceof HttpResponse response) {
      informational = isInformational(response);
    }
    if (informational) {
      // a 1xx and its content, the final response follows, nothing to decide or time yet
      super.write(ctx, msg, promise);
      return;
    }
    if (!responding) {
      responding = true;
      var response = (HttpResponse) msg;
      keepAlive =
          requestKeepAlive
              && !receiving
              // shutting down: the client opens a new connection, which the next instance serves
              && !closing
              && HttpUtil.isKeepAlive(response)
              && isSelfDefinedMessageLength(response);
      if (!keepAlive) {
        HttpUtil.setKeepAlive(response, false);
      } else {
        // Keep-Alive header values is not specified in HTTP/1.1, however, it is a good practice
        // to avoid the client from sending a new requests while the server closes the connection
        // also server should send a 408 response before closing the connection
        // https://developer.mozilla.org/en-US/docs/Web/HTTP/Reference/Headers/Keep-Alive
        response
            .headers()
            .set(
                LegacyHeaderNames.KEEP_ALIVE,
                "timeout=" + config.receiveTimeoutSeconds() + ", max=123");
        response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
      }
      task.cancel();
      task =
          new TimeoutTask(ctx, config.sendTimeoutSeconds()) {
            @Override
            public void fire() {
              proxyMetrics.countTimeout(ctx, SEND_BODY_IDLE);
              RequestLoggingHandler.reportOutcome(ctx, RequestOutcome.RESPONSE_WRITE_TIMEOUT);
              ctx.fireExceptionCaught(new WriteTimeoutException());
            }
          };
    }
    promise =
        promise
            .unvoid()
            .addListener(
                future -> {
                  task.touch();
                  if (!(msg instanceof LastHttpContent)) {
                    return;
                  }
                  if (receiving) {
                    // an early response, keepAlive is false
                    closeAfterRequest = true;
                    task.cancel();
                    task =
                        new TimeoutTask(ctx, config.receiveTimeoutSeconds()) {
                          @Override
                          public void fire() {
                            proxyMetrics.countTimeout(ctx, RECEIVE_AFTER_SEND);
                            ctx.close();
                          }
                        };
                    return;
                  }
                  if (!keepAlive || closing) {
                    // closing: the shutdown started after the response headers were written
                    ctx.close();
                    return;
                  }
                  idle = true;
                  task.cancel();
                  task =
                      new TimeoutTask(ctx, config.receiveTimeoutSeconds()) {
                        @Override
                        public void fire() {
                          answerRequestTimeout(ctx, receiveIdlePhase());
                        }
                      };
                });
    super.write(ctx, msg, promise);
  }

  /// The request announces a body, so the client may still be sending when the response starts
  private static boolean hasBody(HttpRequest request) {
    return HttpUtil.isTransferEncodingChunked(request)
        || HttpUtil.getContentLength(request, 0L) > 0;
  }

  /// A 1xx response, which precedes the final response, see [#write]
  private static boolean isInformational(HttpResponse response) {
    return response.status().codeClass() == HttpStatusClass.INFORMATIONAL;
  }

  /// The client can tell the end of the response without the connection closing, the condition of
  /// keep-alive, see the class doc
  private static boolean isSelfDefinedMessageLength(HttpResponse response) {
    String contentType = response.headers().get(HttpHeaderNames.CONTENT_TYPE);
    return HttpUtil.isContentLengthSet(response)
        || HttpUtil.isTransferEncodingChunked(response)
        || (contentType != null
            && contentType.regionMatches(true, 0, MULTIPART_PREFIX, 0, MULTIPART_PREFIX.length()))
        || response.status().code() == HttpResponseStatus.NO_CONTENT.code();
  }

  /// The one timer of a connection: an idle deadline, `timeoutSeconds` after the last
  /// [#touch], optionally capped by a fixed deadline with its own action, see [#cap]. At most one
  /// future is scheduled, at the nearer of the two deadlines or earlier; a run before the deadline
  /// schedules the rest of the delay.
  private abstract static class TimeoutTask implements Runnable {
    private final ChannelHandlerContext ctx;
    private final long timeoutNs;
    private long lastTimeActiveNs;
    private ScheduledFuture<?> future;

    /// Time the scheduled future runs, valid while `future` is set
    private long scheduledNs;

    /// Action of the cap, or `null` when the timer is not capped
    private Runnable capFire;

    /// The fixed deadline of the cap, valid while `capFire` is set
    private long capNs;

    TimeoutTask(ChannelHandlerContext ctx, long timeoutSeconds) {
      this.ctx = ctx;
      this.timeoutNs = TimeUnit.SECONDS.toNanos(timeoutSeconds);
      lastTimeActiveNs = now();
      schedule();
    }

    private long now() {
      return ctx.executor().ticker().nanoTime();
    }

    private void touch() {
      lastTimeActiveNs = now();
    }

    /// Caps the timer by a fixed deadline `seconds` from now, which [#touch] does not move. When it
    /// is due, `fire` runs instead of [#fire]. The future is moved only when the cap is nearer
    /// than the time it is scheduled for.
    private void cap(long seconds, Runnable fire) {
      capNs = now() + TimeUnit.SECONDS.toNanos(seconds);
      capFire = fire;
      if (capNs - scheduledNs < 0) {
        cancel();
        schedule();
      }
    }

    private void cancel() {
      if (future != null) {
        future.cancel(false);
        future = null;
      }
    }

    /// The nearer of the idle deadline and the cap
    private long deadlineNs() {
      long deadline = lastTimeActiveNs + timeoutNs;
      if (capFire != null && capNs - deadline < 0) {
        return capNs;
      }
      return deadline;
    }

    private void schedule() {
      scheduledNs = deadlineNs();
      future = ctx.executor().schedule(this, scheduledNs - now(), TimeUnit.NANOSECONDS);
    }

    @Override
    public void run() {
      // Netty fires channelInactive in a later event-loop task than the close, so a due timer can
      // run after the close but before channelInactive cancels it.
      if (!ctx.channel().isOpen()) {
        return;
      }
      long now = now();
      if (deadlineNs() - now > 0) {
        schedule();
        return;
      }
      future = null;
      if (lastTimeActiveNs + timeoutNs - now <= 0) {
        fire();
      } else {
        // due, but not idle: the cap is due
        capFire.run();
      }
    }

    public abstract void fire();
  }

  public static class UpstreamResponseTimeoutException extends ChannelException {}

  public static class WriteTimeoutException extends ChannelException {}
}
