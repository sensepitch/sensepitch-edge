package org.sensepitch.edge;

import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelException;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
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
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/// Watches the HTTP request and the response pass through and implements the timeouts of the
/// client connection: receiving the HTTP request, waiting for the response, sending it. There is
/// only one timeout active at a point in time. The response timeout is actually a timeout for our
/// upstream. Once the upstream starts responding the handler switches to the send timeout. The
/// send timeout triggers when the client takes no byte of the response any more, which covers
/// upstream and receiver stalls.
///
/// The send timeout is an idle timeout only, there is no total and no minimum rate for sending:
/// a slow reader keeps the connection as long as it takes bytes. Progress is a completed write
/// and also a part of a message that the transport took from Netty's outbound buffer (the current
/// message changed, or its [ChannelOutboundBuffer#currentProgress()]), so a slow but steady reader
/// of one large part is not cut off. The outbound buffer is looked at only when the timeout is
/// due, like Netty's `IdleStateHandler` with `observeOutput`; progress since the last look moves
/// the timeout by `sendTimeoutSeconds` from then, so a stall after a taken byte is noticed up to
/// twice the timeout after that byte, without a timer per write. Messages added to the outbound
/// buffer are no progress, e.g. the empty buffer [DownstreamHandler] writes to flush while the
/// channel is not writable.
///
/// Every timeout is counted in [ProxyMetrics#ingressTimeoutCounter] with the phase it ended:
/// - [#RECEIVE_HANDSHAKE] the TLS handshake was not complete when the receive timeout passed; the
///   connection is closed without a response, there is no TLS session to send an HTTP answer
/// - [#RECEIVE_HEAD] waiting for the head of the HTTP request and receiving it, from the connection
///   or from the end of the previous response; there is no separate head timeout. A connection
///   with TLS established gets a 408, also when the client has sent no byte of a request yet
/// - [#RECEIVE_BODY_IDLE] the body stalled for the receive timeout
/// - [#RECEIVE_BODY_TOTAL] the body was not complete after `receiveBodyTimeoutSeconds`
/// - [#RECEIVE_BODY_RATE] the body arrived slower than `minReceiveBodyBytesPerSecond`
/// - [#SEND_BODY_IDLE] the client took no byte of the response for the send timeout
/// - [LingeringClose#LINGER] a bound of the staged close after an answer to an incomplete request,
///   see below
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
/// When the connection ends after a response while the HTTP request is not complete, the client
/// may still be sending: after such an early response, a 408, or the answer to a head or a body
/// the codec could not decode. The connection is then closed in stages, see [LingeringClose]: the
/// output is shut down, what the client still sends is dropped, and the connection closes on the
/// client's close or a bound, counted with [LingeringClose#LINGER]. Closing a socket with unread
/// received data makes the TCP stack send a reset, which may discard the response at the client
/// before it was read (what NGINX's `lingering_close` avoids). The handlers that write such an
/// answer through this handler close with [LingeringClose#CLOSE], so they leave the close to this
/// decision. A connection that ends after a complete request is closed at once.
///
/// The idle receive timeout is moved by every part of the request, so it does not bound a body
/// that is sent slowly. For a request with a body the current timer is capped by a fixed deadline,
/// `receiveBodyTimeoutSeconds` from the complete head (see [ConnectionConfig]). When the body
/// is not complete by then and no final response has started, the client gets a 408 and the
/// connection is closed, counted with [#RECEIVE_BODY_TOTAL]. The timer is capped as well by the
/// minimum body rate: the body must be complete by the complete head plus
/// `receiveBodyGraceSeconds` plus the received body bytes divided by
/// `minReceiveBodyBytesPerSecond`, like Apache's `MinRate`. That deadline moves later with every
/// received byte, so it is computed when the timer runs. When it passes, the client gets a 408,
/// counted with [#RECEIVE_BODY_RATE]. When several are due at once, the idle timeout wins, then
/// the total. The rate counts only the time in which the edge reads from the client: while the
/// edge itself holds the client's reads, waiting for the upstream connect ([DownstreamHandler]) or
/// for an upstream that does not take the body fast enough ([ForwardHandler]), the rate deadline
/// stands still and moves later by the time of the pause, see [#receivePaused]. The idle timeout
/// and the total run on during such a pause, they still bound an upstream that stalls.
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
/// HTTP pipelining is not supported, [RequestLoggingHandler] and [DownstreamHandler] refuse a
/// request during an exchange. A request head that arrives after the last content of the final
/// response was written, while that write is still pending, e.g. to a slow reader, starts the
/// next exchange: it gets the receive timeout instead of the send timeout of the previous
/// response, and the completion of the pending write leaves the timer and the keep-alive state of
/// the new exchange alone (each head counts an exchange, the listener of a write checks it). If
/// the connection closes after that response, the request is not passed on, all its messages are
/// released, and the connection closes when the write completes. In the production pipeline the
/// [RequestLoggingHandler] in front already drops such a request, so it is neither logged nor
/// counted; this handler drops it as well when it runs without one.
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
  static final String RECEIVE_BODY_RATE = "receive_body_rate";
  static final String SEND_BODY_IDLE = "send_body_idle";

  /// The edge stopped or resumed reading from the client, see [#receivePaused]
  enum ReceivePause {
    PAUSED,
    RESUMED
  }

  private final ConnectionConfig config;
  private final Consumer<Channel> shutdownDelivered;
  private boolean responding = false;
  private TimeoutTask task;

  private final ProxyMetrics proxyMetrics;
  private final LingeringClose.Settings linger;

  /// The connection stays open after the current response, decided when the response starts
  private boolean keepAlive;

  /// The current request allows keep-alive, see [HttpUtil#isKeepAlive]
  private boolean requestKeepAlive;

  /// The client is still sending the body of the request, see the class doc
  private boolean receiving;

  /// The current HTTP request was received and decoded completely, its head without a body or its
  /// last content, so the client sends nothing more for it; when the connection ends while this is
  /// not set, it lingers, see the class doc
  private boolean requestComplete;

  /// The response being written is informational (1xx), the final response follows. Set by every
  /// response head, so a 1xx without its `LastHttpContent` cannot hide the final response
  private boolean informational;

  /// No exchange in progress: before the first HTTP request, and after a response on a
  /// keep-alive connection
  private boolean idle = true;

  /// The proxy shuts down, the connection closes after the current response
  private boolean closing;

  /// Counts the request heads, so the listener of a response write acts only while its exchange is
  /// the current one, see the class doc
  private int exchange;

  /// The last content of a final response after which the connection is closed was written; the
  /// messages of a request read after it are released, see the class doc
  private boolean lastResponse;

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
    linger = LingeringClose.Settings.of(config, proxyMetrics);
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
    // written from here, so it does not pass #write; a head or a body was still expected
    LingeringClose.closeAfter(ctx.writeAndFlush(response), linger);
  }

  /// Tells the [IngressTimeoutHandler] of the client channel that the edge stopped (`paused`) or
  /// resumed reading from the client, so the time of the pause does not count against the minimum
  /// body rate, see the class doc. Callable from any thread: the event is passed through the
  /// client pipeline, which runs it on the client's event loop. Without an [IngressTimeoutHandler]
  /// the event reaches the end of the pipeline and is dropped. A caller ends every pause it starts
  /// on each path that keeps the exchange going, e.g. a failed upstream connect, whose body is
  /// still read: while paused the rate deadline is never due. A pause left when the exchange ends
  /// is dropped with its timer, see [#write].
  static void receivePaused(Channel client, boolean paused) {
    client.pipeline().fireUserEventTriggered(paused ? ReceivePause.PAUSED : ReceivePause.RESUMED);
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
    if (evt instanceof ReceivePause pause) {
      task.pause(pause == ReceivePause.PAUSED);
      return;
    }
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
    if (lastResponse && !receiving) {
      // a request after the last response, read while its write is pending; the close follows
      ReferenceCountUtil.release(msg);
      return;
    }
    if (msg instanceof HttpRequest request) {
      exchange++;
      if (!idle) {
        // the last write of the previous response is pending (a head during the exchange is
        // refused in front), its send timeout is not for this request, see the class doc
        task.cancel();
        task = receiveIdleTask(ctx);
      }
      idle = false;
      responding = false;
      receiving = hasBody(request);
      requestKeepAlive = HttpUtil.isKeepAlive(request);
      // without a body the request is complete with its head, see the class doc
      requestComplete = !receiving && request.decoderResult().isSuccess();
      if (receiving && config.receiveBodyTimeoutSeconds() > 0) {
        task.cap(
            config.receiveBodyTimeoutSeconds(),
            () -> answerRequestTimeout(ctx, RECEIVE_BODY_TOTAL));
      }
      if (receiving && config.minReceiveBodyBytesPerSecond() > 0) {
        task.rate(
            config.receiveBodyGraceSeconds(),
            config.minReceiveBodyBytesPerSecond(),
            () -> answerRequestTimeout(ctx, RECEIVE_BODY_RATE));
      }
    }
    if (msg instanceof LastHttpContent last) {
      receiving = false;
      // the codec discards what follows a part it could not decode, the client may still send
      requestComplete = last.decoderResult().isSuccess();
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
      if (msg instanceof HttpContent content) {
        task.received(content.content().readableBytes());
      }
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
      task.observeOutput();
    }
    if (msg instanceof LastHttpContent && (!keepAlive || closing)) {
      lastResponse = true;
    }
    int writtenExchange = exchange;
    promise =
        promise
            .unvoid()
            .addListener(
                future -> {
                  if (writtenExchange != exchange) {
                    // the next request arrived while this write was pending, its state is set
                    return;
                  }
                  task.touch();
                  if (!(msg instanceof LastHttpContent)) {
                    return;
                  }
                  if (!keepAlive || closing) {
                    // closing: the shutdown started after the response headers were written
                    task.cancel();
                    if (requestComplete) {
                      ctx.close();
                    } else {
                      // e.g. an early response while the body is received, keepAlive is false
                      LingeringClose.start((ChannelFuture) future, linger);
                    }
                    return;
                  }
                  idle = true;
                  // a 408 for the next head is a new response, written and timed as such, and
                  // lingers, since that head is expected
                  responding = false;
                  requestComplete = false;
                  task.cancel();
                  task = receiveIdleTask(ctx);
                });
    super.write(ctx, msg, promise);
  }

  /// The timer while waiting for the next request on a keep-alive connection and receiving it
  private TimeoutTask receiveIdleTask(ChannelHandlerContext ctx) {
    return new TimeoutTask(ctx, config.receiveTimeoutSeconds()) {
      @Override
      public void fire() {
        answerRequestTimeout(ctx, receiveIdlePhase());
      }
    };
  }

  /// The request announces a body, so the client may still be sending when the response starts;
  /// also used by [RequestBodyNotAllowedHandler] and [HttpToHttpsRedirectHandler]
  static boolean hasBody(HttpRequest request) {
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
  /// [#touch], optionally capped by a fixed deadline, see [#cap], and by a minimum rate, see
  /// [#rate], each with its own action. At most one future is scheduled, at the nearest of the
  /// deadlines or earlier; a run before the deadline schedules the rest of the delay. While the
  /// client reads are paused, see [#pause], the rate deadline is not due.
  private abstract static class TimeoutTask implements Runnable {
    /// Limit of the delay of the rate deadline, far beyond any timeout, so deadlines compare
    /// without overflow
    private static final long MAX_RATE_DELAY_NS = Long.MAX_VALUE / 4;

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

    /// Action of the rate deadline, or `null` when the timer has no minimum rate
    private Runnable rateFire;

    /// Start of the rate deadline, the end of the grace time, valid while `rateFire` is set
    private long rateStartNs;

    /// The minimum rate, valid while `rateFire` is set
    private long bytesPerSecond;

    /// Bytes received, see [#received]
    private long receivedBytes;

    /// The edge holds the client's reads, see [#pause]
    private boolean paused;

    /// Bytes the transport takes from the outbound buffer count as activity, see [#observeOutput]
    private boolean observesOutput;

    /// The outbound buffer had a current message at the last look, see [#outputProgressed]
    private boolean outputPending;

    /// Identity hash of the current message of the outbound buffer at the last look
    private int outputMessage;

    /// Progress of the current message of the outbound buffer at the last look
    private long outputProgress;

    /// Start of the current pause, valid while `paused` is set
    private long pausedSinceNs;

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
      if (observesOutput) {
        outputProgressed();
      }
    }

    /// Lets bytes that the transport takes from the outbound buffer count as activity when the
    /// idle deadline is due, see the class doc of [IngressTimeoutHandler]
    private void observeOutput() {
      observesOutput = true;
      outputProgressed();
    }

    /// Whether the transport took bytes from the outbound buffer since the last look: the current
    /// message, which was there before, was removed or its progress moved. Only the head of the
    /// buffer is looked at, so a message added at its end is no progress. Remembers what it saw.
    private boolean outputProgressed() {
      ChannelOutboundBuffer buffer = ctx.channel().unsafe().outboundBuffer();
      if (buffer == null) {
        // closed, or a QUIC stream, which has none: a write completes when QUIC took it within
        // the flow control window, so there a completed write is the only progress
        return false;
      }
      Object current = buffer.current();
      int message = System.identityHashCode(current);
      long progress = buffer.currentProgress();
      boolean progressed =
          outputPending && (message != outputMessage || progress != outputProgress);
      outputPending = current != null;
      outputMessage = message;
      outputProgress = progress;
      return progressed;
    }

    /// Caps the timer by a fixed deadline `seconds` from now, which [#touch] does not move. When it
    /// is due, `fire` runs instead of [#fire]. The future is moved only when the cap is nearer
    /// than the time it is scheduled for.
    private void cap(long seconds, Runnable fire) {
      capNs = now() + TimeUnit.SECONDS.toNanos(seconds);
      capFire = fire;
      scheduleIfNearer();
    }

    /// Caps the timer by a minimum rate: a deadline `graceSeconds` from now plus the time the
    /// bytes [#received] take at `bytesPerSecond`. When it is due, `fire` runs instead of
    /// [#fire]. Received bytes move the deadline later, so it is computed when the timer runs.
    private void rate(long graceSeconds, long bytesPerSecond, Runnable fire) {
      rateStartNs = now() + TimeUnit.SECONDS.toNanos(graceSeconds);
      // a pause that began before counts from here, the rate starts now
      pausedSinceNs = now();
      this.bytesPerSecond = bytesPerSecond;
      rateFire = fire;
      scheduleIfNearer();
    }

    /// Notes that the edge stopped (`true`) or resumed (`false`) reading from the client. The time
    /// in between moves the start of the rate deadline later, so the client is not blamed for the
    /// edge's own backpressure. While paused the rate deadline is not due; a run of the future
    /// reschedules for the other deadlines. A repeated call with the same state is ignored.
    private void pause(boolean pause) {
      if (pause == paused) {
        return;
      }
      paused = pause;
      if (pause) {
        pausedSinceNs = now();
        return;
      }
      rateStartNs += now() - pausedSinceNs;
      scheduleIfNearer();
    }

    /// Records received bytes for the rate deadline, no scheduling
    private void received(int bytes) {
      receivedBytes += bytes;
    }

    /// The deadline of the minimum rate. The delay is limited, so that a huge byte count cannot
    /// overflow into the past.
    private long rateDeadlineNs() {
      long delayNs = (long) (receivedBytes * 1e9 / bytesPerSecond);
      return rateStartNs + Math.min(delayNs, MAX_RATE_DELAY_NS);
    }

    /// Moves the future when a new cap is nearer than the time it is scheduled for
    private void scheduleIfNearer() {
      if (deadlineNs() - scheduledNs < 0) {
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

    /// The nearest of the idle deadline and the caps
    private long deadlineNs() {
      long deadline = lastTimeActiveNs + timeoutNs;
      if (capFire != null && capNs - deadline < 0) {
        deadline = capNs;
      }
      if (rateFire != null && !paused && rateDeadlineNs() - deadline < 0) {
        deadline = rateDeadlineNs();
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
        if (observesOutput && outputProgressed()) {
          // the client took bytes of a message since the last look, see the class doc
          touch();
          schedule();
          return;
        }
        fire();
      } else if (capFire != null && capNs - now <= 0) {
        capFire.run();
      } else {
        // due, but neither idle nor the cap: the rate deadline is due
        rateFire.run();
      }
    }

    public abstract void fire();
  }

  public static class UpstreamResponseTimeoutException extends ChannelException {}

  public static class WriteTimeoutException extends ChannelException {}
}
