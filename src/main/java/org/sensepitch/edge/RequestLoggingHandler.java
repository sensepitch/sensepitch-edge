package org.sensepitch.edge;

import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpStatusClass;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Ticker;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

/// Listens to incoming and outgoing http messages and collects all relevant information during
/// request processing and calls the request logger when the final response's last content is
/// written. Informational responses keep the same request open.
///
/// One exchange is logged at a time, with one line. A request head that arrives while the exchange
/// is in progress, before the last content of its final response was written, is pipelined, which
/// the edge does not support. It neither replaces the exchange nor counts as started. When the
/// [DownstreamHandler] of the exchange is waiting for or sending the response, it refuses the
/// head right here, before any handler behind this one sees it: [SiteSelectorHandler] would
/// replace the [DownstreamHandler] of the exchange and route the head to a new upstream, and the
/// protection could answer it before the first response. The refusal ends the exchange with a 400
/// while waiting or a close while responding, see [DownstreamHandler#refuseAnotherRequest], and
/// every message read afterwards is released. Without such an exchange the head is passed on
/// unchanged and its body does not count; the handler further in refuses it. Either way the
/// exchange is logged as the request the client sent first. A request head that arrives after the
/// last content of the final response was written, while that write is still pending, e.g. to a
/// slow reader, logs the exchange as completed and starts the next one. Limitation: a later
/// failure of that write is not reported, the exchange was logged already. When that response
/// closes the connection, i.e. it does not allow keep-alive or the shutdown had started when its
/// last content was written (the decision of [IngressTimeoutHandler]), there is no next exchange:
/// the head and every message read afterwards are released without being passed on, logged or
/// counted, and the pending write logs the exchange with its real result (RFC 9112, section 9.6).
///
/// It also assigns each request its W3C trace context and sets the `traceparent` header that is
/// sent to upstream, see [TraceContext] and [TraceContextConfig].
///
/// Note on concurrency: there is no concurrent activity on this object. All its events run on the
/// event loop of the client channel; the writes of an upstream channel on another event loop are
/// handed over to it by Netty, see [Upstream#connect].
///
/// @author Jens Wilke
public class RequestLoggingHandler extends ChannelDuplexHandler implements RequestBackedLogInfo {

  private static final ProxyLogger LOG = ProxyLogger.get(RequestLoggingHandler.class);

  private static final CountByteIoHandler DUMMY_COUNT_BYTE_IO_HANDLER = new CountByteIoHandler();

  /// Construct a mock http request in case we don't have a request, which can happen if the request
  /// was malformed or receive timed out. We don't use a HttpRequest singleton, maybe we want to add
  /// headers, like set the host, if its known.
  private static final HttpRequest MOCK_REQUEST =
      new DefaultHttpRequest(NIL_VERSION, NIL_METHOD, "/");

  private static final HttpResponse ABORTED_RESPONSE =
      new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(499, "Aborted"));

  static {
    MOCK_REQUEST.headers().set(HttpHeaderNames.HOST, SanitizeHostHandler.NIL_HOST);
  }

  private long contentBytes = 0;
  private HttpRequest request;
  private HttpResponse response;
  private boolean informationalResponse;

  /// The last content of the final response of the exchange was written, its write may be
  /// pending; the exchange is over for the next request head, see the class doc
  private boolean lastContentWritten;

  /// A request head arrived while the exchange was in progress, its content is not counted, see
  /// the class doc
  private boolean pipelined;

  /// A pipelined head was refused, or a head arrived after the last content of a response that
  /// closes the connection; either way the connection closes and every message read afterwards is
  /// released, see the class doc
  private boolean discardReads;

  /// The final response of the exchange allows keep-alive, see [HttpUtil#isKeepAlive]
  private boolean responseKeepAlive;

  /// The connection closes after the last content written, see [#lastContentWritten]: the final
  /// response does not allow keep-alive, or the shutdown had started when it was written. The
  /// same decision as [IngressTimeoutHandler], which sets `Connection: close` before this handler
  /// sees the response head.
  private boolean closesAfterLastContent;

  /// The shutdown drain reached the connection, see [TrackIngressConnectionsHandler#drain()]
  private boolean shuttingDown;

  private long requestStartTime;
  private final RequestLogger logger;
  private Channel channel;
  private Throwable error;
  private int requestCount;
  private Ticker ticker;
  private long connectionEstablishedNanos;
  private long requestStartTimeNanos;
  private long requestCompleteTimeNanos;

  /// When we start sending the first byte of the final response
  private long responseStartedTimeNanos;

  /// When everything was received
  private long responseReceivedTimeNanos;

  private long bytesReceivedStart;
  private long bytesSentStart;
  CountByteIoHandler countByteIoHandler;

  /// The QUIC connection of the request stream, `null` on the TLS listener, set when the channel
  /// becomes active
  private QuicConnectionHandler quic;

  private final ProxyMetrics metrics;
  private final boolean trustTraceparent;

  /// Supplies the id of the active configuration, `null` in tests
  private final Supplier<String> configIds;

  private long requestBodyBytes;
  private Upstream upstream;

  /// In flight counter of `upstream`, decremented when the request is logged
  private LongAdder upstreamInFlight;

  private RequestOutcome outcome;
  private int upstreamStatus;
  private String route;
  private String configId;
  private ProxyMetrics.DeflectorOutcome protectionOutcome;

  /// Reported by the handler that wrote the response, the last report wins, see [ResponseSource]
  private ResponseSource responseSource;

  /// A final response head was written, so the edge answered when no source was reported
  private boolean responseWritten;

  private TraceContext traceContext;
  private String clientTraceparent;

  /// Headers as the client sent them, from the [FingerprintHandler] before this handler
  private FingerprintHandler.ClientHeaders clientHeaders = FingerprintHandler.ClientHeaders.NONE;

  /// The TLS parameters of the connection, taken from the pipeline with the first request, kept
  /// so they are still there when a request is logged after the channel was deregistered
  private TlsSessionHandler tls;

  /// Handler that never trusts a `traceparent` header from the client
  public RequestLoggingHandler(ProxyMetrics metrics, RequestLogger logger) {
    this(metrics, logger, false);
  }

  /// @param trustTraceparent continue the trace of the client, see
  ///   [TraceContextConfig#trustTraceparent()]
  public RequestLoggingHandler(
      ProxyMetrics metrics, RequestLogger logger, boolean trustTraceparent) {
    this(metrics, logger, trustTraceparent, null);
  }

  /// @param configIds supplies the id of the active configuration, read when a request starts
  public RequestLoggingHandler(
      ProxyMetrics metrics,
      RequestLogger logger,
      boolean trustTraceparent,
      Supplier<String> configIds) {
    this.logger = logger;
    this.metrics = metrics;
    this.trustTraceparent = trustTraceparent;
    this.configIds = configIds;
  }

  @Override
  public void channelRegistered(ChannelHandlerContext ctx) throws Exception {
    ticker = ctx.executor().ticker();
    super.channelRegistered(ctx);
  }

  @Override
  public void channelActive(ChannelHandlerContext ctx) throws Exception {
    countByteIoHandler = ctx.pipeline().get(CountByteIoHandler.class);
    if (countByteIoHandler == null) {
      countByteIoHandler = DUMMY_COUNT_BYTE_IO_HANDLER;
    }
    quic = ClientConnection.quic(ctx.channel());
    connectionEstablishedNanos = ticker.nanoTime();
    super.channelActive(ctx);
  }

  @Override
  public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
    if (discardReads) {
      ReferenceCountUtil.release(msg);
      return;
    }
    if (msg instanceof HttpRequest head) {
      if (request != null) {
        if (!lastContentWritten) {
          if (refuseAnotherRequest(ctx, head)) {
            discardReads = true;
            return;
          }
          pipelined = true;
          super.channelRead(ctx, msg);
          return;
        }
        if (closesAfterLastContent) {
          // no next exchange on this connection, the pending write logs this one, see class doc
          discardReads = true;
          ReferenceCountUtil.release(msg);
          return;
        }
        metrics.countRequestCompleted(request);
        log(ctx);
      }
      pipelined = false;
      request = head;
      if (tls == null) {
        // Proxy#addHttpHandlers refused a pipeline without it
        tls =
            Objects.requireNonNull(
                ctx.pipeline().get(TlsSessionHandler.class), "no TLS session handler");
      }
      clientHeaders = FingerprintHandler.takeClientHeaders(ctx.channel());
      metrics.countRequestStarted(request);
      requestStartTime = System.currentTimeMillis();
      requestStartTimeNanos = ticker.nanoTime();
      response = null;
      informationalResponse = false;
      requestBodyBytes = 0;
      configId = configIds != null ? configIds.get() : null;
      assignTraceContext(request);
    }
    // count before passing on, the content is released further down the pipeline
    if (msg instanceof HttpContent content && !pipelined) {
      requestBodyBytes += content.content().readableBytes();
      if (msg instanceof LastHttpContent) {
        requestCompleteTimeNanos = ticker.nanoTime();
      }
    }
    super.channelRead(ctx, msg);
  }

  /// Lets the [DownstreamHandler] of the exchange refuse a pipelined head before any handler
  /// behind this one sees it, see the class doc
  ///
  /// @return `false` if no [DownstreamHandler] has an active exchange
  private static boolean refuseAnotherRequest(ChannelHandlerContext ctx, HttpRequest head) {
    ChannelHandlerContext exchange = ctx.pipeline().context(DownstreamHandler.class);
    return exchange != null
        && ((DownstreamHandler) exchange.handler()).refuseAnotherRequest(exchange, head);
  }

  /// Assigns the trace context of the request and sets the `traceparent` header for upstream. A
  /// trusted, valid header of the client is continued with a new span id, otherwise a new trace is
  /// started and a `tracestate` of the client is removed, since it belongs to the client's trace.
  private void assignTraceContext(HttpRequest request) {
    clientTraceparent = request.headers().get(TraceContext.TRACEPARENT);
    TraceContext parent = trustTraceparent ? TraceContext.parse(request) : null;
    if (parent != null) {
      traceContext = parent.child();
    } else {
      traceContext = TraceContext.generate();
      request.headers().remove(TraceContext.TRACESTATE);
    }
    request.headers().set(TraceContext.TRACEPARENT, traceContext.header());
  }

  @Override
  public void flush(ChannelHandlerContext ctx) throws Exception {
    if (request != null && response != null && responseStartedTimeNanos == 0) {
      responseStartedTimeNanos = ticker.nanoTime();
    }
    super.flush(ctx);
  }

  @Override
  public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise)
      throws Exception {
    if (msg instanceof HttpResponse httpResponse) {
      informationalResponse = httpResponse.status().codeClass() == HttpStatusClass.INFORMATIONAL;
      if (!informationalResponse) {
        response = httpResponse;
        responseKeepAlive = HttpUtil.isKeepAlive(httpResponse);
        responseWritten = true;
        contentBytes = 0;
      }
    }
    if (informationalResponse) {
      informationalResponse = !(msg instanceof LastHttpContent);
      super.write(ctx, msg, promise);
      return;
    }
    // Content written before a final failed write reached the client, the final write did not.
    long contentBytesBeforeWrite = contentBytes;
    // HttpResponse may have content as well
    if (msg instanceof HttpContent httpContent) {
      contentBytes += httpContent.content().readableBytes();
    }
    if (msg instanceof LastHttpContent lastHttpContent) {
      consolidateTimes();
      // in case of a timeout we send a timeout response. make sure we have
      // a mock request to not confuse loggers
      if (request == null) {
        // don't send to logging
        // request = MOCK_REQUEST;
      } else {
        lastContentWritten = true;
        closesAfterLastContent = shuttingDown || !responseKeepAlive;
        HttpRequest exchange = request;
        promise = promise.unvoid();
        promise.addListener(
            future -> {
              // logged already, at the close or when the next request arrived
              if (request != exchange) {
                return;
              }
              if (future.isSuccess()) {
                metrics.countRequestCompleted(request);
              } else {
                metrics.countRequestAborted(request);
                setException(future.cause());
                abortResponse(contentBytesBeforeWrite);
              }
              log(ctx);
            });
      }
    }
    super.write(ctx, msg, promise);
  }

  /// A failed response write means the client did not receive the complete response. The log
  /// reports status 499 instead of the status generated by the edge or upstream. When an upstream
  /// was involved, its generated status is kept in [RequestLogInfo#upstreamStatus()]: the status
  /// replaced by a fallback page, or the upstream response status of an aborted delivery.
  private void abortResponse(long deliveredContentBytes) {
    if (upstream != null && upstreamStatus == 0 && response != null) {
      upstreamStatus = response.status().code();
    }
    response = ABORTED_RESPONSE;
    contentBytes = deliveredContentBytes;
    setOutcome(RequestOutcome.CLIENT_ABORTED);
  }

  private void log(ChannelHandlerContext ctx) {
    channel = ctx.channel();
    responseReceivedTimeNanos = ticker.nanoTime();
    metrics.countRequestOutcome(request, outcome());
    try {
      logger.logRequest(this);
      requestCount++;
      if (quic != null) {
        quic.requestLogged();
      }
    } catch (Throwable e) {
      LOG.incrementAndWarnOnce(
          metrics.requestLogErrorCounter,
          ProxyLogger.NO_LABELS,
          ctx.channel(),
          "Error logging request",
          e);
    }
    // reset times for keep alive requests
    requestStartTime = System.currentTimeMillis();
    connectionEstablishedNanos = ticker.nanoTime();
    requestCompleteTimeNanos = responseStartedTimeNanos = 0;
    bytesReceivedStart = countByteIoHandler.getBytesReceived();
    bytesSentStart = countByteIoHandler.getBytesSent();
    request = null;
    lastContentWritten = false;
    upstream = null;
    if (upstreamInFlight != null) {
      upstreamInFlight.decrement();
      upstreamInFlight = null;
    }
    outcome = null;
    upstreamStatus = 0;
    route = null;
    configId = null;
    protectionOutcome = null;
    responseSource = null;
    responseWritten = false;
    traceContext = null;
    clientTraceparent = null;
    clientHeaders = FingerprintHandler.ClientHeaders.NONE;
  }

  private void consolidateTimes() {
    long now = ticker.nanoTime();
    // optional, since done by flush, however, we save a timer call
    if (responseStartedTimeNanos == 0) {
      responseStartedTimeNanos = now;
    }
    // not yet received LastHttpContent from ingress, assume it was complete already
    // special case may happen (in testing), if upstream response is already processed
    // before we receive the last content
    // This can also be a request timeout
    if (requestCompleteTimeNanos == 0) {
      requestCompleteTimeNanos = now;
    }
    if (requestStartTimeNanos == 0) {
      requestStartTimeNanos = now;
    }
  }

  /// The request logging handler of the pipeline
  ///
  /// @return the handler, or `null` if the pipeline has none, e.g. in tests
  static RequestLoggingHandler find(ChannelHandlerContext ctx) {
    return ctx.pipeline().get(RequestLoggingHandler.class);
  }

  /// Reports who produced the response to the request logging handler of the pipeline, if any,
  /// see [#setResponseSource]
  static void reportResponseSource(ChannelHandlerContext ctx, ResponseSource source) {
    RequestLoggingHandler handler = find(ctx);
    if (handler != null) {
      handler.setResponseSource(source);
    }
  }

  /// Reports why the request ends to the request logging handler of the pipeline, if any. Must be
  /// called before the response is written, the request may be logged when the write completes.
  static void reportOutcome(ChannelHandlerContext ctx, RequestOutcome outcome) {
    RequestLoggingHandler handler = find(ctx);
    if (handler != null) {
      handler.setOutcome(outcome);
    }
  }

  // The setters below ignore reports while no request is in progress, so a late report, e.g. after
  // the response was written and the request logged, cannot leak into the next request.

  /// Reports why the request ends, the first report of a request wins
  public void setOutcome(RequestOutcome outcome) {
    if (request != null && this.outcome == null) {
      this.outcome = outcome;
    }
  }

  /// Reports who produced the response, the last report wins: a handler nearer the client
  /// replaces the response of one further in, see [ResponseSource]
  public void setResponseSource(ResponseSource source) {
    if (request != null) {
      this.responseSource = source;
    }
  }

  /// Called by the [FallbackHandler] with the status of the replaced upstream response
  public void setUpstreamStatus(int status) {
    if (request != null) {
      this.upstreamStatus = status;
    }
  }

  /// Called by the [SiteSelectorHandler] with the matched route
  public void setRoute(String route) {
    if (request != null) {
      this.route = route;
    }
  }

  /// Called by the [DeflectorHandler] with its outcome
  public void setProtectionOutcome(ProxyMetrics.DeflectorOutcome outcome) {
    if (request != null) {
      this.protectionOutcome = outcome;
    }
  }

  /// Called by the [DownstreamHandler] with the upstream selected for the request
  public void setUpstream(Upstream upstream) {
    if (request != null) {
      this.upstream = upstream;
      upstreamInFlight = metrics.upstreamRequestsInFlight(upstream);
      upstreamInFlight.increment();
    }
  }

  public void setException(Throwable throwable) {
    if (error == null) {
      error = throwable;
    }
  }

  /// Write a log if the connection is closed before the full response is received. Rationale: In
  /// case of a PUT or POST the request may have an effect, so we should also log it. In this case
  /// we set contentBytes to 0, because the contentBytes do not reflect
  /// Notes the start of the shutdown, which closes the connection after the current response,
  /// see [#closesAfterLastContent]
  @Override
  public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
    if (evt == TrackIngressConnectionsHandler.ShutdownEvent.SHUTDOWN) {
      shuttingDown = true;
    }
    super.userEventTriggered(ctx, evt);
  }

  @Override
  public void channelInactive(ChannelHandlerContext ctx) throws Exception {
    if (request != null) {
      metrics.countRequestAborted(request);
      contentBytes = 0;
      response = ABORTED_RESPONSE;
      setOutcome(RequestOutcome.CLIENT_ABORTED);
      log(ctx);
    }
    super.channelInactive(ctx);
  }

  @Override
  public String connectionId() {
    return DiagnosticLogSink.localChannelId(ClientConnection.of(channel));
  }

  /// On QUIC the requests of the connection, whose streams log one request each
  @Override
  public int connectionRequestCount() {
    return quic != null ? quic.requestsLogged() : requestCount;
  }

  /// [RequestLogInfo#HTTP_3] for a request over QUIC, see there
  @Override
  public HttpVersion protocolVersion() {
    return quic != null ? HTTP_3 : RequestBackedLogInfo.super.protocolVersion();
  }

  @Override
  public InetAddress clientAddress() {
    if (channel != null
        && ClientConnection.remoteAddress(channel) instanceof InetSocketAddress address) {
      return address.getAddress();
    }
    return null;
  }

  @Override
  public int clientPort() {
    if (channel != null
        && ClientConnection.remoteAddress(channel) instanceof InetSocketAddress address) {
      return address.getPort();
    }
    return 0;
  }

  @Override
  public int serverPort() {
    if (channel != null
        && ClientConnection.localAddress(channel) instanceof InetSocketAddress address) {
      return address.getPort();
    }
    return 0;
  }

  @Override
  public RequestOutcome outcome() {
    if (outcome != null) {
      return outcome;
    }
    return RequestOutcome.COMPLETED;
  }

  @Override
  public ResponseSource responseSource() {
    if (responseSource != null) {
      return responseSource;
    }
    return responseWritten ? ResponseSource.EDGE : null;
  }

  @Override
  public int upstreamStatus() {
    return upstreamStatus;
  }

  @Override
  public String route() {
    return route;
  }

  @Override
  public String configId() {
    return configId;
  }

  @Override
  public String protectionOutcome() {
    return protectionOutcome != null ? protectionOutcome.value() : null;
  }

  @Override
  public String upstreamName() {
    return upstream != null ? upstream.name() : null;
  }

  @Override
  public String upstreamTarget() {
    return upstream != null ? upstream.target() : null;
  }

  @Override
  public String tlsProtocol() {
    return tls.protocol();
  }

  @Override
  public String tlsCipher() {
    return tls.cipher();
  }

  @Override
  public String traceId() {
    return traceContext != null ? traceContext.traceId() : null;
  }

  @Override
  public String spanId() {
    return traceContext != null ? traceContext.spanId() : null;
  }

  @Override
  public String traceFlags() {
    return traceContext != null ? traceContext.flags() : null;
  }

  @Override
  public String clientTraceparent() {
    return clientTraceparent;
  }

  @Override
  public long requestBodyBytes() {
    return requestBodyBytes;
  }

  @Override
  public Throwable error() {
    return error;
  }

  @Override
  public HttpRequest request() {
    return request;
  }

  @Override
  public List<CharSequence> clientHeaderNames() {
    return clientHeaders.names();
  }

  @Override
  public List<String> sampleHeaders() {
    return clientHeaders.sample();
  }

  @Override
  public HttpResponse response() {
    return response;
  }

  @Override
  public long contentBytes() {
    return contentBytes;
  }

  @Override
  public long bytesSent() {
    return countByteIoHandler.getBytesSent() - bytesSentStart;
  }

  @Override
  public long bytesReceived() {
    return countByteIoHandler.getBytesReceived() - bytesReceivedStart;
  }

  @Override
  public long requestStartTimeMillis() {
    return requestStartTime;
  }

  @Override
  public long receiveDurationNanos() {
    return requestCompleteTimeNanos - connectionEstablishedNanos;
  }

  @Override
  public long responseTimeNanos() {
    return responseStartedTimeNanos - requestCompleteTimeNanos;
  }

  @Override
  public long totalDurationNanos() {
    return responseReceivedTimeNanos - requestStartTimeNanos;
  }

  public boolean isResponseStarted() {
    return response != null;
  }

  public boolean isRequestReceived() {
    return request != null;
  }

  public boolean isRequestComplete() {
    return requestCompleteTimeNanos > 0;
  }
}
