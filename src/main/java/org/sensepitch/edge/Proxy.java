package org.sensepitch.edge;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.*;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http.*;
import io.netty.handler.codec.http3.Http3FrameToHttpObjectCodec;
import io.netty.handler.codec.quic.QuicSslContext;
import io.netty.handler.codec.quic.QuicStreamChannel;
import io.netty.handler.ssl.OpenSsl;
import io.netty.handler.ssl.SniHandler;
import io.netty.handler.ssl.SslContext;
import io.netty.util.Mapping;
import io.netty.util.concurrent.Future;
import io.prometheus.metrics.model.registry.PrometheusRegistry;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.sensepitch.edge.config.KeyInjector;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.introspector.BeanAccess;
import org.yaml.snakeyaml.introspector.Property;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.representer.Representer;

/// Minimal HTTP/1.1 proxy without aggregation, with keep-alive and basic logging.
///
/// Routing, known hosts, certificates and the IP lookup live in an [EdgeState], which
/// [#reload(ProxyConfig)] replaces at runtime. Shutdown budgets also use the active configuration;
/// other settings are fixed at construction.
///
/// A private lock serializes reloads and the start of shutdown. State publication and shutdown
/// completion use atomic references for readers outside that lock. Shutdown drains and waits
/// after releasing it.
public class Proxy implements ProxyContext {

  private static final ProxyLogger LOG = ProxyLogger.get(Proxy.class);

  private static final Consumer<Channel> NO_INGRESS_SHUTDOWN_SIGNAL = channel -> {};

  /// Start of the diagnostic log lines that mark the phases of [#shutdown()], so an operator sees
  /// that the shutdown arrived and how long it took. Without the colon of the lines for a phase
  /// that ran out of time (`Shutdown: ...`), so the two kinds are told apart.
  static final String SHUTDOWN_STARTED = "Shutdown started";

  static final String SHUTDOWN_STOPPED_ACCEPTING = "Shutdown stopped accepting connections";

  static final String SHUTDOWN_COMPLETE = "Shutdown complete";

  /// Label of the request log records not sent yet, in the shutdown start and drain lines
  static final String UNSENT_REQUEST_LOG_RECORDS = "unsent request log records ";

  private final Object lock = new Object();

  /// Monotonic shutdown time, a possibly spurious delay wait, and a timed future wait, injected
  /// for deterministic shutdown tests.
  private final LongSupplier shutdownNanoTime;

  private final LongConsumer shutdownWaitNanos;

  private final BiPredicate<CompletableFuture<?>, Long> shutdownAwaitMillis;

  /// Fired on an ingress event loop when the shutdown drain reached the connection, a test seam
  private final Consumer<Channel> ingressShutdownDelivered;

  private final Dummy404Handler dummy404Handler = new Dummy404Handler();
  private final TrackIngressConnectionsHandler trackIngressConnectionsHandler;
  private final ProxyConfig config;
  private final ConnectionConfig connectionConfig;

  /// Metrics of this proxy, registered also when the export is disabled
  private final PrometheusRegistry metricsRegistry = new PrometheusRegistry();

  /// `null` if the metrics export is disabled
  private final MetricsServer metricsServer;

  // replaced under the lock after construction; volatile for the lock-free readers on the
  // request path
  private volatile EdgeState state;

  /// Reads the known hosts of the current state at every scrape, the state is set before the
  /// metrics server starts
  private final ProxyMetrics metrics = new ProxyMetrics(() -> state.knownHosts());

  /// Delegates to the current state, so the SNI handler picks up reloaded certificates
  private final Mapping<String, SslContext> hostToContext = host -> state.ssl().map(host);

  /// The QUIC contexts of the current state, like [#hostToContext]
  private final Mapping<String, QuicSslContext> hostToQuicContext =
      host -> state.ssl().mapQuic(host);

  /// Read once, the event loops are sized by it, see [#environment()]
  private final ProxyEnvironment environment;

  /// Chosen once, all channels of the proxy use it, see [Transport#current()]
  private final Transport transport = Transport.current();

  private final EventLoopGroup eventLoopGroup;

  /// Accepts the connections, set by [#start()], closed first on [#shutdown()]. Volatile because
  /// start and shutdown access it without the reload lock, possibly from different threads.
  private volatile EventLoopGroup bossGroup;

  /// Published by `start` and read by shutdown without the reload lock
  private volatile Channel serverChannel;

  /// The plain HTTP listener, `null` when `listen.httpPort` is `0` (disabled)
  private volatile Channel httpServerChannel;

  /// The HTTP/3 listener, `null` unless `listen.quic.enable`
  private volatile QuicListener quicListener;

  /// Announces the HTTP/3 listener on the TLS listener, `null` unless `listen.quic.enable`
  private final AltSvcHandler altSvcHandler;

  /// Completed by [#start()] when [#serverChannel] and [#httpServerChannel] are published, or
  /// binding failed; `null` before `start`. Set under `lock`, so a [#shutdown()] either finds it
  /// and waits for it before closing the listeners, or `start` finds the shutdown and binds
  /// nothing. A listener the OS accepts on is not published yet: without the wait a shutdown
  /// right after the port answered missed it and left it open.
  private volatile CompletableFuture<Void> listenersBound;

  /// Completed when the shutdown is done, set under `lock` by the first [#shutdown()] call.
  /// Volatile for the lock-free readers [#isShuttingDown()] and [#shutdownWaiters()].
  private volatile CompletableFuture<Void> shutdown;

  /// Downloads into the scratch directory, see [ProcessConfig#scratchDirectory()], closed on
  /// shutdown
  private final ScratchDownloads downloads;

  /// Request log destinations plus the metrics per status code, closed on shutdown
  private final RequestLogger requestLogger;

  /// The request log destinations, replaced on a configuration reload
  private final ReloadableRequestLogger requestLogDestinations;

  /// Metrics shared by all request log destinations, including their circuit breakers, see
  /// [#circuitBreakers()]
  private final RequestLogMetrics requestLogMetrics;

  private final SanitizeHostHandler sanitizeHostHandler =
      new SanitizeHostHandler(() -> state.knownHosts());

  /// Read per connection and request, so a reload applies, see [FingerprintConfig]
  private final Supplier<FingerprintConfig> fingerprintConfigs = () -> state.config().fingerprint();

  private final Ja4HeaderHandler ja4HeaderHandler;
  private final FingerprintHandler fingerprintHandler;
  private final RequestLogOutput requestLogOutput;
  private final boolean trustTraceparent;

  /// Id of the active configuration, read by the request logging handler per request
  private final Supplier<String> configIds = () -> state.configId();

  // guarded by lock
  /// The files the active configuration read, see [#referencedFiles()]
  private Map<Path, ConfigFiles.Fingerprint> referencedFiles;

  /// The files the last rejected configuration tried to read, until a reload is applied
  private Map<Path, ConfigFiles.Fingerprint> candidateFiles = Map.of();

  /// Proxy writing the request log to standard out, see [AsyncRequestLogWriter]
  public Proxy(ProxyConfig config) {
    this(config, AsyncRequestLogWriter.standardOut());
  }

  /// @param requestLogOutput destination of the request log, tests pass a capture here. The proxy
  ///   closes it on [#shutdown()].
  public Proxy(ProxyConfig config, RequestLogOutput requestLogOutput) {
    this(
        config,
        requestLogOutput,
        System::nanoTime,
        LockSupport::parkNanos,
        Proxy::awaitUninterruptibly,
        NO_INGRESS_SHUTDOWN_SIGNAL,
        ProxyEnvironment.current());
  }

  /// In `environment` instead of the JVM's, e.g. with a default scratch directory, a test seam
  Proxy(ProxyConfig config, RequestLogOutput requestLogOutput, ProxyEnvironment environment) {
    this(
        config,
        requestLogOutput,
        System::nanoTime,
        LockSupport::parkNanos,
        Proxy::awaitUninterruptibly,
        NO_INGRESS_SHUTDOWN_SIGNAL,
        environment);
  }

  /// Shutdown test seams; production uses the monotonic system clock, park, timed future join and
  /// a no-op signal.
  Proxy(
      ProxyConfig config,
      RequestLogOutput requestLogOutput,
      LongSupplier shutdownNanoTime,
      LongConsumer shutdownWaitNanos) {
    this(
        config,
        requestLogOutput,
        shutdownNanoTime,
        shutdownWaitNanos,
        Proxy::awaitUninterruptibly,
        NO_INGRESS_SHUTDOWN_SIGNAL,
        ProxyEnvironment.current());
  }

  /// [#Proxy(ProxyConfig, RequestLogOutput, LongSupplier, LongConsumer)] with a timed wait for
  /// shutdown futures and a signal fired on an ingress event loop when the shutdown drain reached
  /// the connection.
  Proxy(
      ProxyConfig config,
      RequestLogOutput requestLogOutput,
      LongSupplier shutdownNanoTime,
      LongConsumer shutdownWaitNanos,
      BiPredicate<CompletableFuture<?>, Long> shutdownAwaitMillis,
      Consumer<Channel> ingressShutdownDelivered) {
    this(
        config,
        requestLogOutput,
        shutdownNanoTime,
        shutdownWaitNanos,
        shutdownAwaitMillis,
        ingressShutdownDelivered,
        ProxyEnvironment.current());
  }

  /// All seams, see the constructors above
  private Proxy(
      ProxyConfig config,
      RequestLogOutput requestLogOutput,
      LongSupplier shutdownNanoTime,
      LongConsumer shutdownWaitNanos,
      BiPredicate<CompletableFuture<?>, Long> shutdownAwaitMillis,
      Consumer<Channel> ingressShutdownDelivered,
      ProxyEnvironment environment) {
    this.environment = environment;
    this.shutdownNanoTime = shutdownNanoTime;
    this.shutdownWaitNanos = shutdownWaitNanos;
    this.shutdownAwaitMillis = shutdownAwaitMillis;
    this.ingressShutdownDelivered = ingressShutdownDelivered;
    this.requestLogOutput = requestLogOutput;
    config = KeyInjector.injectAllMapKeys(config);
    // first, so the log shows the configuration before what is built from it, and next to the
    // error of a configuration rejected at the start
    dumpConfig(config);
    if (config.listen() == null) {
      throw new IllegalArgumentException("Missing listen configuration");
    }
    // Validate the entire shutdown budget before allocating runtime resources.
    config.checkShutdownBudget();
    if (config.listen().connection() == null) {
      connectionConfig = ConnectionConfig.DEFAULT;
    } else {
      connectionConfig = config.listen().connection();
    }
    eventLoopGroup =
        new MultiThreadIoEventLoopGroup(
            environment.eventLoopThreads(), transport.ioHandlerFactory());
    this.config = config;
    QuicConfig quic = config.listen().quic();
    altSvcHandler = quic.enable() ? new AltSvcHandler(quic.advertisedPort()) : null;
    // added unconditionally, so a client can never spoof the fingerprint headers
    ja4HeaderHandler = new Ja4HeaderHandler(fingerprintConfigs);
    fingerprintHandler = new FingerprintHandler(fingerprintConfigs);
    expose(metrics);
    trackIngressConnectionsHandler = expose(new TrackIngressConnectionsHandler());
    expose(new NettyAllocatorMetrics());
    expose(SslSetup.metrics(() -> state.ssl()));
    trustTraceparent = config.traceContext() != null && config.traceContext().trustTraceparent();
    ConfigFiles files = new ConfigFiles();
    downloads = expose(ScratchDownloads.create(this::downloadArrived));
    List<DownloadSource> sources;
    EdgeState initial;
    try {
      sources = downloads.sources(config, files);
      initial = EdgeState.build(this, config, null, files, missing(sources));
    } catch (RuntimeException e) {
      downloads.close();
      throw e;
    }
    LOG.info("Certificates loaded:" + initial.ssl().certificateList());
    // the destinations share the metrics of the standard out writer, a metric name can be
    // registered only once
    requestLogMetrics =
        requestLogOutput instanceof AsyncRequestLogWriter writer
            ? writer.metrics()
            : new RequestLogMetrics();
    requestLogDestinations =
        RequestLoggerFactory.create(
            config.requestLog(), requestLogOutput, requestLogMetrics, eventLoopGroup, files);
    state = initial;
    referencedFiles = files.snapshot().files();
    expose(requestLogMetrics);
    requestLogger =
        new DistributingRequestLogger(
            requestLogDestinations, expose(new ExposeRequestCountPerStatusCodeHandler()));
    // last, so a configuration error does not leave a running server behind
    metricsServer = startMetricsServer();
    // after everything that can fail, so a failed construction leaves no download thread
    downloads.refreshPeriodically(sources);
  }

  /// Activates a new configuration. Routing, known hosts, certificates, the IP lookup and the
  /// request log destinations are replaced; unchanged upstreams, an unchanged IP lookup and
  /// unchanged request log destinations are kept. Changes of settings that
  /// need a restart are logged as a warning and ignored. Requests on keep-alive connections use
  /// the new configuration from their next request on. A download of the scratch directory without
  /// a copy, e.g. after `ipLookup.ipInfo.token` was added, does not delay the reload: the
  /// configuration is applied without the data, the copy is downloaded in the background, and the
  /// edge is not ready until it arrives, see [#missingDownloads()].
  ///
  /// A reload and the start of the shutdown run one at a time: a shutdown waits for a running
  /// reload, a reload after the shutdown started is rejected.
  ///
  /// @return applied, or rejected with the reason if the configuration is invalid or the proxy
  ///   shuts down. The error is logged and the current configuration stays active.
  public ReloadResult reload(ProxyConfig newConfig) {
    synchronized (lock) {
      if (shutdown != null) {
        LOG.info("Configuration reload skipped, shutting down");
        return ReloadResult.rejected("Shutting down");
      }
      EdgeState current = state;
      EdgeState next;
      ReloadableRequestLogger.Prepared requestLog;
      List<DownloadSource> sources;
      ConfigFiles files = new ConfigFiles();
      try {
        newConfig = KeyInjector.injectAllMapKeys(newConfig);
        warnAboutRestartOnlyChanges(newConfig);
        newConfig.checkShutdownBudget();
        sources = downloads.sources(newConfig, files);
        next = EdgeState.build(this, newConfig, current, files, missing(sources));
        // last, nothing can fail after it, so the destinations it created are always applied
        requestLog = requestLogDestinations.prepare(newConfig.requestLog(), files);
      } catch (RuntimeException e) {
        LOG.error("Configuration rejected, keeping the active configuration: " + e, e);
        // watched as well, so a fixed file is tried again without touching the configuration
        candidateFiles = files.snapshot().files();
        return ReloadResult.rejected("Configuration rejected: " + e.getMessage());
      }
      state = next;
      downloads.refreshPeriodically(sources);
      current.closeReplacedBy(next, eventLoopGroup);
      requestLog.apply();
      referencedFiles = files.snapshot().files();
      candidateFiles = Map.of();
      String diff = ConfigDiff.diff(toYaml(current.config()), toYaml(next.config()));
      if (diff.isEmpty()) {
        LOG.info("Configuration reloaded, no changes");
      } else {
        LOG.info("Configuration reloaded, changes:\n" + diff);
      }
      String certificateChanges = next.ssl().certificateChanges(current.ssl());
      // unchanged certificates are the common case, the configuration line above covers the reload
      if (!certificateChanges.isEmpty()) {
        LOG.info("Certificates reloaded, changes:" + certificateChanges);
      }
      return ReloadResult.APPLIED;
    }
  }

  private void warnAboutRestartOnlyChanges(ProxyConfig cfg) {
    if (cfg.listen() == null) {
      throw new IllegalArgumentException("Missing listen configuration");
    }
    ListenConfig was = config.listen();
    ListenConfig now = cfg.listen();
    warnIfChanged("listen.address", was.address(), now.address());
    warnIfChanged("listen.httpsPort", was.httpsPort(), now.httpsPort());
    warnIfChanged("listen.httpPort", was.httpPort(), now.httpPort());
    warnIfChanged("listen.redirectHttpsPort", was.redirectHttpsPort(), now.redirectHttpsPort());
    warnIfChanged("listen.connection", was.connection(), now.connection());
    warnIfChanged("listen.quic", was.quic(), now.quic());
    warnIfChanged("metrics", config.metrics(), cfg.metrics());
    warnIfChanged("traceContext", config.traceContext(), cfg.traceContext());
    warnIfChanged("admin", config.admin(), cfg.admin());
  }

  private static void warnIfChanged(String key, Object was, Object now) {
    if (!Objects.equals(was, now)) {
      LOG.warn("Configuration change of '" + key + "' needs a restart, ignored");
    }
  }

  /// The currently active state, for tests
  EdgeState state() {
    return state;
  }

  /// The downloads whose copy the active state lacks, by the name of their source, for the
  /// readiness probe: the edge is not ready until every downloaded copy is read, see
  /// [ScratchDownloads]. Read per call, so the state built after the arrival applies.
  public Set<String> missingDownloads() {
    return state.missingDownloads();
  }

  /// The names of the sources without a copy, for [EdgeState#build]; [ScratchDownloads] downloads
  /// them in the background once the state is active
  private static Set<String> missing(List<DownloadSource> sources) {
    return sources.stream()
        .filter(source -> !source.present())
        .map(DownloadSource::name)
        .collect(Collectors.toUnmodifiableSet());
  }

  /// Reads a copy the active state lacks, called by [ScratchDownloads] on its thread after a new
  /// copy arrived: the active configuration is reloaded. This is needed without a
  /// [ConfigFileWatcher], with the configuration from the environment; with one, it may reload
  /// a second time, without changes. Package-private, so a test calls it as the downloader does.
  void downloadArrived(DownloadSource source) {
    EdgeState active = state;
    if (active.missingDownloads().contains(source.name())) {
      reload(active.config());
    }
  }

  /// The distinct network targets of the active state's upstreams, for the readiness probe. Read
  /// per call, so a reload applies to the next probe.
  public Set<String> upstreamTargets() {
    return state.upstreams().networkTargets();
  }

  /// The files the active configuration read: TLS keys and certificates, secrets, response pages,
  /// IP databases and the listing of the known crawler zips, see [ConfigFiles#list(Path, String)],
  /// with their fingerprints when they were read. [ConfigFileWatcher] reloads when one of them
  /// changes. After a rejected reload also the files the rejected configuration tried to read,
  /// missing ones included, with the fingerprints it saw, so fixing such a file retries the
  /// reload.
  public Map<Path, ConfigFiles.Fingerprint> referencedFiles() {
    synchronized (lock) {
      if (candidateFiles.isEmpty()) {
        return referencedFiles;
      }
      Map<Path, ConfigFiles.Fingerprint> files = new HashMap<>(referencedFiles);
      files.putAll(candidateFiles);
      return Map.copyOf(files);
    }
  }

  public static void dumpConfig(ProxyConfig proxyConfig) {
    LOG.info("Configuration:\n" + toYaml(proxyConfig));
  }

  /// The configuration as YAML, for the log and [EdgeState#configId(ProxyConfig)]. The
  /// dump masks each [SecretConfig] value and omits class tags so it can be loaded again
  /// after restoring the secrets.
  static String toYaml(ProxyConfig proxyConfig) {
    DumperOptions options = new DumperOptions();
    options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
    options.setIndent(2);
    options.setPrettyFlow(true);
    Representer repr = new MaskingRepresenter(options);
    repr.getPropertyUtils().setBeanAccess(BeanAccess.FIELD);
    Yaml yaml = new Yaml(repr, options);
    return yaml.dump(proxyConfig);
  }

  /// Dumps a [SecretConfig] with its value masked and the records as plain mappings, for
  /// [#toYaml(ProxyConfig)]
  private static final class MaskingRepresenter extends Representer {

    MaskingRepresenter(DumperOptions options) {
      super(options);
      representers.put(
          SecretConfig.class,
          data -> {
            SecretConfig secret = (SecretConfig) data;
            Map<String, String> fields = new LinkedHashMap<>();
            if (secret.value() != null) {
              fields.put("value", SecretConfig.MASK);
            } else {
              fields.put("file", secret.file());
            }
            return representMapping(Tag.MAP, fields, DumperOptions.FlowStyle.AUTO);
          });
    }

    /// A plain mapping instead of a global class tag, which the configuration loader rejects
    @Override
    protected MappingNode representJavaBean(Set<Property> properties, Object javaBean) {
      MappingNode node = super.representJavaBean(properties, javaBean);
      node.setTag(Tag.MAP);
      return node;
    }
  }

  /// Registers the collectors in the [#metricsRegistry()]
  private <T extends HasMultipleMetrics> T expose(T objectWithMetrics) {
    objectWithMetrics.registerCollectors(metricsRegistry::register);
    return objectWithMetrics;
  }

  /// @return the started server or `null`, if the metrics export is disabled
  private MetricsServer startMetricsServer() {
    MetricsConfig metricsConfig = config.metrics();
    if (metricsConfig == null) {
      metricsConfig = MetricsConfig.DEFAULT;
    }
    if (metricsConfig.disabled()) {
      return null;
    }
    PrometheusConfig prometheusConfig = metricsConfig.prometheus();
    if (prometheusConfig == null) {
      prometheusConfig = PrometheusConfig.DEFAULT;
    }
    return MetricsServer.start(prometheusConfig, metricsRegistry);
  }

  /// All metrics of this proxy, also if the export is disabled
  PrometheusRegistry metricsRegistry() {
    return metricsRegistry;
  }

  /// Binds the listeners and serves until the HTTPS listener is closed by [#shutdown()], which
  /// also runs when the start fails. Binds nothing once a shutdown started.
  public void start() throws Exception {
    CompletableFuture<Void> bound = new CompletableFuture<>();
    synchronized (lock) {
      if (shutdown != null) {
        LOG.info("Shutdown started before the start, not listening");
        return;
      }
      listenersBound = bound;
    }
    bossGroup = new MultiThreadIoEventLoopGroup(1, transport.ioHandlerFactory());
    try {
      ChannelFuture f;
      try {
        f = bindListeners();
      } finally {
        bound.complete(null);
      }
      LOG.info("Open SSL: " + OpenSsl.versionString() + ", transport: " + transport.name());
      LOG.info(
          "Proxy listening on " + config.listen().address() + ":" + config.listen().httpsPort());
      LOG.trace("tracing enabled");
      // when the JVM is stopped, e.g. by SIGTERM, the JVM exits when the hook returns
      Runtime.getRuntime().addShutdownHook(new Thread(this::shutdown, "shutdown"));
      f.channel().closeFuture().sync();
    } finally {
      shutdown();
    }
  }

  /// Binds the HTTPS listener, the plain HTTP listener and the HTTP/3 listener and publishes them,
  /// for [#start()]
  ///
  /// @return the bind of the HTTPS listener, whose close ends `start`
  private ChannelFuture bindListeners() throws InterruptedException {
    ServerBootstrap sb = new ServerBootstrap();
    // deliberately no allocator is set, here or in DefaultUpstream, so both sides use
    // ByteBufAllocator.DEFAULT. That is netty's AdaptiveByteBufAllocator, whose javadoc still
    // calls it experimental, so watch sensepitch_netty_allocator_used_memory_bytes. To pin a
    // different one, -Dio.netty.allocator.type switches it globally, or use childOption() here
    // for the accepted connections; option() would only cover the listening socket.
    sb.group(bossGroup, eventLoopGroup)
        .channel(transport.serverSocketChannel())
        // .option(ChannelOption.SO_SNDBUF, 1 * 1024) // testing
        .childHandler(
            new ChannelInitializer<SocketChannel>() {
              @Override
              protected void initChannel(SocketChannel ch) {
                final ChannelPipeline pipeline = ch.pipeline();
                pipeline.addLast(trackIngressConnectionsHandler);
                if (fingerprintConfigs.get().ja4().enable()) {
                  // must see the raw ClientHello, so before TLS is terminated
                  pipeline.addLast(new Ja4Handler(metrics));
                }
                pipeline.addLast(new SniHandler(hostToContext));
                pipeline.addLast(new TlsSessionHandler());
                pipeline.addLast(new CountByteIoHandler());
                pipeline.addLast(newHttpServerCodec());
                addHttpHandlers(pipeline);
              }
            });
    String addr = config.listen().address();
    int port = config.listen().httpsPort();
    ChannelFuture f = sb.bind(new InetSocketAddress(addr, port)).sync();
    serverChannel = f.channel();
    bindPlainHttpListener(addr);
    if (config.listen().quic().enable()) {
      quicListener =
          QuicListener.bind(
              eventLoopGroup,
              transport,
              environment.eventLoopThreads(),
              addr,
              config.listen().quic(),
              connectionConfig,
              metrics,
              hostToQuicContext,
              trackIngressConnectionsHandler,
              quicRequestStreamInitializer);
    }
    return f;
  }

  /// Sets up the pipeline of an HTTP/3 request stream, the place of the TLS listener's
  /// `ChannelInitializer`: the byte count sees the stream's bytes before Netty's HTTP/3 frame
  /// codec, the [TlsSessionHandler] replays the TLS events of the connection, the
  /// [Http3ErrorForwarder] passes the codec's errors on to the [ExceptionHandler], and Netty's
  /// `Http3FrameToHttpObjectCodec` turns the frames into the `HttpObject`s of the request
  /// pipeline, presented like the TCP listener's by [Http3RequestNormalizer], see
  /// [#addHttpHandlers]. A stream the shutdown's GOAWAY excluded is rejected, see
  /// [QuicConnectionHandler#acceptStream(QuicStreamChannel)].
  private final ChannelInitializer<QuicStreamChannel> quicRequestStreamInitializer =
      new ChannelInitializer<>() {
        @Override
        protected void initChannel(QuicStreamChannel stream) {
          if (!QuicConnectionHandler.of(stream.parent()).acceptStream(stream)) {
            return;
          }
          ChannelPipeline pipeline = stream.pipeline();
          pipeline.addFirst(new CountByteIoHandler());
          pipeline.addLast(new TlsSessionHandler());
          pipeline.addLast(HTTP3_ERROR_FORWARDER);
          pipeline.addLast(new Http3FrameToHttpObjectCodec(true));
          pipeline.addLast(new Http3RequestNormalizer());
          addHttpHandlers(pipeline);
        }
      };

  /// Binds the plain HTTP listener when [ListenConfig#httpPort()] is set, reusing the accept
  /// group of the HTTPS listener, and publishes it as [#httpServerChannel]. The listener only
  /// answers with an HTTPS redirect, see [HttpToHttpsRedirectHandler], or a 408, see
  /// [PlainHttpReceiveTimeoutHandler].
  private void bindPlainHttpListener(String addr) throws InterruptedException {
    int httpPort = config.listen().httpPort();
    if (httpPort == 0) {
      return;
    }
    ServerBootstrap httpSb = new ServerBootstrap();
    httpSb
        .group(bossGroup, eventLoopGroup)
        .channel(transport.serverSocketChannel())
        .childHandler(
            new ChannelInitializer<SocketChannel>() {
              @Override
              protected void initChannel(SocketChannel ch) {
                addPlainHttpHandlers(ch.pipeline());
              }
            });
    ChannelFuture httpFuture = httpSb.bind(new InetSocketAddress(addr, httpPort)).sync();
    httpServerChannel = httpFuture.channel();
    LOG.info("Proxy redirecting HTTP to HTTPS on " + addr + ":" + httpPort);
  }

  /// The HTTP codec of both listeners, with the size limits of the request head from
  /// [ConnectionConfig#maxInitialLineLength()] and [ConnectionConfig#maxHeaderSize()]
  HttpServerCodec newHttpServerCodec() {
    return new HttpServerCodec(
        new HttpDecoderConfig()
            .setMaxInitialLineLength(connectionConfig.maxInitialLineLength())
            .setMaxHeaderSize(connectionConfig.maxHeaderSize()));
  }

  /// Tracks a plain HTTP connection and installs the codec, [PlainHttpReceiveTimeoutHandler] and
  /// [HttpToHttpsRedirectHandler].
  void addPlainHttpHandlers(ChannelPipeline pipeline) {
    pipeline.addLast(trackIngressConnectionsHandler);
    pipeline.addLast(newHttpServerCodec());
    pipeline.addLast(new PlainHttpReceiveTimeoutHandler(connectionConfig, metrics));
    pipeline.addLast(
        new HttpToHttpsRedirectHandler(
            config.listen().effectiveRedirectHttpsPort(),
            () -> state.knownHosts(),
            metrics,
            connectionConfig));
  }

  /// Reports shutdown as soon as it starts, before the listener closes, for admin readiness probes.
  public boolean isShuttingDown() {
    return shutdown != null;
  }

  /// Callers blocked in [#shutdown()] waiting for the first call, for tests. The wait in
  /// `CompletableFuture.join` registers a dependent on the first call's future.
  int shutdownWaiters() {
    CompletableFuture<Void> running = shutdown;
    return running == null ? 0 : running.getNumberOfDependents();
  }

  /// Shuts down gracefully within [ShutdownConfig#timeoutMillis()], and faster
  /// when everything is done earlier:
  ///
  /// 1. Marks readiness false, then keeps accepting and serving for
  ///    [ShutdownConfig#acceptGraceMillis()], within the same deadline as the following
  ///    phases.
  /// 2. Stops accepting connections. A [#start()] still binding its listeners finishes that first,
  ///    so no listener is left open.
  /// 3. Closes idle connections, the others after their response, see
  ///    [TrackIngressConnectionsHandler#drain()]. Waits for that until only the drain timeout
  ///    of the request log is left, see [RequestLogConfig#drainTimeoutMillis()].
  /// 4. Shuts down the event loops, which closes the remaining connections, their exchanges
  ///    are logged as aborted. Each loop writes its end marker into the request log when it ends.
  /// 5. Waits until the request log destinations sent everything, or the shutdown timeout is
  ///    over.
  ///
  /// A reload in progress completes first, later reloads are rejected, see [#reload(ProxyConfig)].
  /// The start, the end of accepting and the end are logged at `INFO`, a phase that runs out of
  /// time is logged with what was left. Can be called more than once,
  /// e.g. by the shutdown hook and by [#start()], the later calls wait for the first.
  /// Does not stop process-wide Log4j2: other proxy instances or the embedding application may
  /// still need it. The command-line application [Main] owns logging shutdown.
  public void shutdown() {
    CompletableFuture<Void> done = new CompletableFuture<>();
    CompletableFuture<Void> running;
    // waits for a running reload, see reload()
    synchronized (lock) {
      running = shutdown;
      if (running == null) {
        shutdown = done;
      }
    }
    if (running != null) {
      running.join();
      return;
    }
    try {
      shutdownOnce();
    } finally {
      done.complete(null);
    }
  }

  private void shutdownOnce() {
    ProxyConfig active = state.config();
    ShutdownConfig shutdownConfig = active.process().shutdown();
    long totalMillis = shutdownConfig.timeoutMillis();
    long drainMillis = active.requestLog().drainTimeoutMillis();
    long start = shutdownNanoTime.getAsLong();
    long connectionsDeadline = start + TimeUnit.MILLISECONDS.toNanos(totalMillis - drainMillis);
    long deadline = start + TimeUnit.MILLISECONDS.toNanos(totalMillis);
    LOG.info(
        SHUTDOWN_STARTED
            + ", accept grace "
            + shutdownConfig.acceptGraceMillis()
            + " ms, timeout "
            + totalMillis
            + " ms, connections "
            + trackIngressConnectionsHandler.activeConnections()
            + ", requests in flight "
            + metrics.ingressRequestsInFlight()
            + ", "
            + UNSENT_REQUEST_LOG_RECORDS
            + requestLogDestinations.unsent());
    // no rename into place, and no reload, during the shutdown
    downloads.close();
    awaitAcceptGrace(start + TimeUnit.MILLISECONDS.toNanos(shutdownConfig.acceptGraceMillis()));
    CompletableFuture<Void> bound = listenersBound;
    if (bound != null) {
      // a start still binding publishes its listeners first, see listenersBound
      bound.join();
    }
    if (serverChannel != null || httpServerChannel != null) {
      if (serverChannel != null) {
        serverChannel.close().syncUninterruptibly();
      }
      if (httpServerChannel != null) {
        httpServerChannel.close().syncUninterruptibly();
      }
      if (quicListener != null) {
        // the open QUIC connections need the socket until they drained
        quicListener.stopAccepting();
      }
      bossGroup.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS);
      LOG.info(SHUTDOWN_STOPPED_ACCEPTING);
    }
    if (!shutdownAwaitMillis.test(
        toCompletableFuture(trackIngressConnectionsHandler.drain()),
        remainingMillis(connectionsDeadline))) {
      LOG.info(
          "Shutdown: requests still in flight after "
              + TimeUnit.NANOSECONDS.toMillis(shutdownNanoTime.getAsLong() - start)
              + " ms, total "
              + metrics.ingressRequestsInFlight()
              + ", by upstream "
              + metrics.upstreamRequestsInFlight()
              + ", closing the connections");
    }
    if (quicListener != null) {
      quicListener.close();
    }
    long drainStart = shutdownNanoTime.getAsLong();
    // the calling thread may have logged as well, e.g. a test driving an EmbeddedChannel
    requestLogDestinations.endThread();
    CompletableFuture<Void> loops =
        toCompletableFuture(
            eventLoopGroup.shutdownGracefully(0, remainingMillis(deadline), TimeUnit.MILLISECONDS));
    // finished after the loops ended: a loop that logs for the first time while closing its
    // connections still gets a batcher
    boolean drained =
        shutdownAwaitMillis.test(
            loops.thenCompose(done -> requestLogDestinations.finish()), remainingMillis(deadline));
    if (!drained) {
      LOG.info(
          "Shutdown: request log not drained after "
              + TimeUnit.NANOSECONDS.toMillis(shutdownNanoTime.getAsLong() - drainStart)
              + " ms, "
              + UNSENT_REQUEST_LOG_RECORDS
              + requestLogDestinations.unsent());
      if (!eventLoopGroup.isTerminated()) {
        LOG.info("Shutdown: event loop group still running");
      }
    }
    requestLogOutput.close();
    if (metricsServer != null) {
      metricsServer.close();
    }
    LOG.info(
        SHUTDOWN_COMPLETE
            + " after "
            + TimeUnit.NANOSECONDS.toMillis(shutdownNanoTime.getAsLong() - start)
            + " ms");
  }

  /// Keeps the listener open through propagation, tolerating spurious wakeups and interruption.
  /// Like the other shutdown waits, this restores interruption only after the wait finishes.
  private void awaitAcceptGrace(long deadlineNanos) {
    boolean interrupted = Thread.interrupted();
    try {
      long remaining;
      while ((remaining = deadlineNanos - shutdownNanoTime.getAsLong()) > 0) {
        shutdownWaitNanos.accept(remaining);
        interrupted |= Thread.interrupted();
      }
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /// Adapts a Netty [Future] so both shutdown drain phases share [#shutdownAwaitMillis].
  private static CompletableFuture<Void> toCompletableFuture(Future<?> nettyFuture) {
    if (nettyFuture.isDone()) {
      return CompletableFuture.completedFuture(null);
    }
    CompletableFuture<Void> completed = new CompletableFuture<>();
    nettyFuture.addListener(ignored -> completed.complete(null));
    return completed;
  }

  /// Waits uninterruptibly for `future` up to `timeoutMillis`, returning whether it completed in
  /// time. Used for the connection and request log drain phases of [#shutdown()].
  static boolean awaitUninterruptibly(CompletableFuture<?> future, long timeoutMillis) {
    return future
        .thenApply(ignored -> true)
        .completeOnTimeout(false, timeoutMillis, TimeUnit.MILLISECONDS)
        .join();
  }

  private long remainingMillis(long deadlineNanos) {
    return Math.max(0, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - shutdownNanoTime.getAsLong()));
  }

  private static final Http3ErrorForwarder HTTP3_ERROR_FORWARDER = new Http3ErrorForwarder();

  private static final StripEdgeHeadersHandler STRIP_EDGE_HEADERS_HANDLER =
      new StripEdgeHeadersHandler();

  private static final StrictTransportSecurityHandler STRICT_TRANSPORT_SECURITY_HANDLER =
      new StrictTransportSecurityHandler();

  private static final DecoderFailureHandler DECODER_FAILURE_HANDLER = new DecoderFailureHandler();

  private static final RequestBodyNotAllowedHandler REQUEST_BODY_NOT_ALLOWED_HANDLER =
      new RequestBodyNotAllowedHandler();

  /// Adds the HTTP handlers of a connection behind its TLS handlers, the request pipeline. Fails
  /// closed: only encrypted traffic may enter it, see `doc/design/encrypted-transport.md`, so a
  /// pipeline without TLS in front is refused once, when the channel is set up, not per request.
  /// The exception makes Netty's `ChannelInitializer` close the connection and log it; that is a
  /// wiring bug that fails every connection of the listener, not a request level event, so it is
  /// not counted. Tests drive the handlers on an `EmbeddedChannel` with a stand-in for the
  /// [TlsSessionHandler], see `ProxyConstructBDDTest`.
  ///
  /// @throws IllegalStateException if the pipeline has no [TlsSessionHandler], or no TLS, see
  ///   [TlsSessionHandler#requireTls(ChannelPipeline)]
  void addHttpHandlers(ChannelPipeline pipeline) {
    TlsSessionHandler tls = pipeline.get(TlsSessionHandler.class);
    if (tls == null) {
      throw new IllegalStateException("No TLS session handler in front of the request pipeline");
    }
    tls.requireTls(pipeline);
    // first, so every response written by the handlers below carries the policy
    pipeline.addLast(STRICT_TRANSPORT_SECURITY_HANDLER);
    if (altSvcHandler != null && !(pipeline.channel() instanceof QuicStreamChannel)) {
      pipeline.addLast(altSvcHandler);
    }
    pipeline.addLast(STRIP_EDGE_HEADERS_HANDLER);
    // takes the headers before any handler below changes their order
    pipeline.addLast(fingerprintHandler);
    pipeline.addLast(sanitizeHostHandler);
    // logger sits between codec and rest so it sees header modifications
    // from the timeout and keep-alive handling below
    pipeline.addLast(
        new RequestLoggingHandler(metrics, requestLogger, trustTraceparent, configIds));
    pipeline.addLast(
        new IngressTimeoutHandler(connectionConfig, metrics, ingressShutdownDelivered));
    // answers an undecodable request before any handler serves it; logged and timed by the above
    pipeline.addLast(DECODER_FAILURE_HANDLER);
    pipeline.addLast(REQUEST_BODY_NOT_ALLOWED_HANDLER);
    if (connectionConfig.maxRequestBodyBytes() > 0) {
      pipeline.addLast(new RequestBodyLimitHandler(connectionConfig.maxRequestBodyBytes()));
    }
    pipeline.addLast(new IpTraitsHandler(state.ipTraitsLookup()));
    pipeline.addLast(ja4HeaderHandler);
    // Resolve these per request so reloads apply to existing keep-alive connections.
    pipeline.addLast(new UnservicedHost.Handler(() -> state.unservicedHost()));
    pipeline.addLast("siteSelector", new SiteSelectorHandler(() -> state.siteSelector()));
    pipeline.addLast("fallback", dummy404Handler);
    pipeline.addLast("protection", dummy404Handler);
    pipeline.addLast("proxy", dummy404Handler);
    pipeline.addLast("exception", new ExceptionHandler(metrics));
  }

  /// The circuit breakers of the request log destinations, for the admin endpoint that forces
  /// a breaker open or closed for maintenance. There are no upstream breakers yet, see
  /// [CircuitBreaker].
  CircuitBreakerMetrics circuitBreakers() {
    return requestLogMetrics.circuitBreakers;
  }

  public EventLoopGroup eventLoopGroup() {
    return eventLoopGroup;
  }

  @Override
  public ProxyMetrics metrics() {
    return metrics;
  }

  @Override
  public ProxyEnvironment environment() {
    return environment;
  }

  @Override
  public Transport transport() {
    return transport;
  }

  /// Fixed at startup, a change of `listen.quic` needs a restart
  @Override
  public boolean quicEnabled() {
    return config.listen().quic().enable();
  }

  /// The HTTP/3 listener, `null` unless enabled or before [#start()], for tests
  QuicListener quicListener() {
    return quicListener;
  }
}
