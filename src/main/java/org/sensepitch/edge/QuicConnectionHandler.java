package org.sensepitch.edge;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http3.DefaultHttp3GoAwayFrame;
import io.netty.handler.codec.http3.Http3;
import io.netty.handler.codec.quic.QuicChannel;
import io.netty.handler.codec.quic.QuicPathEvent;
import io.netty.handler.codec.quic.QuicStreamChannel;
import io.netty.handler.ssl.SniCompletionEvent;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.ScheduledFuture;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/// The state of one QUIC connection that the request streams share, the place of the per
/// connection handlers of the TLS listener. One instance per [QuicChannel], first in its pipeline,
/// see [QuicListener]. Runs on the event loop of the connection, as do its streams.
///
/// Handshakes: counted as pending from `handlerAdded` until the connection becomes active, which
/// in Netty's QUIC codec means the handshake is complete, or ends. A connection above
/// [QuicConfig#maxPendingHandshakes()] pending ones, or after the listener stopped accepting on
/// shutdown, is closed at once, one that is not complete
/// after [QuicConfig#handshakeTimeoutSeconds()] is closed by a timer, so a flood of handshakes is
/// bounded without Retry. Each handshake is counted once with its [HandshakeOutcome] in
/// [ProxyMetrics#quicHandshakes]. A failed handshake has no request, so the counter is all that
/// records it, see `doc/design/quic-http3.md`.
///
/// Client address: the address of the first packet, validated by the handshake, then the address
/// of a path the client migrated to once QUIC validated it (RFC 9000 section 9), see
/// [#clientAddress()]. Not [QuicChannel#remoteSocketAddress()]: Netty sets it to the sender of
/// every datagram it receives, before the packet is decrypted, so a forged packet would move it.
/// The [IpTraits] are looked up again only when the IP address changes, see
/// [#ipTraits(IpTraitsLookup)].
///
/// Shutdown: on [TrackIngressConnectionsHandler.ShutdownEvent] the connection sends a GOAWAY
/// (RFC 9114 section 5.2) that admits the request streams opened so far, and closes once they
/// ended; a stream opened after the GOAWAY with a higher id is rejected, see
/// [#acceptStream(QuicStreamChannel)].
///
/// @author Jens Wilke
final class QuicConnectionHandler extends ChannelInboundHandlerAdapter {

  /// The outcome label of [ProxyMetrics#quicHandshakes]
  enum HandshakeOutcome {
    COMPLETED,
    FAILED,
    TIMEOUT,
    REJECTED_LIMIT,
    REJECTED_SHUTDOWN;

    final String label = name().toLowerCase(Locale.ROOT);
  }

  /// HTTP/3 error code of a graceful close, RFC 9114 section 8.1
  static final int H3_NO_ERROR = 0x100;

  /// HTTP/3 error code of a request the server did not process, RFC 9114 section 8.1
  static final int H3_REQUEST_REJECTED = 0x10b;

  /// The distance of two client initiated bidirectional stream ids, RFC 9000 section 2.1
  private static final long STREAM_ID_STEP = 4;

  private static final AttributeKey<QuicConnectionHandler> CONNECTION =
      AttributeKey.valueOf(QuicConnectionHandler.class, "connection");

  private final QuicConfig config;
  private final ProxyMetrics metrics;

  /// The pending handshakes of the listener, shared by its connections
  private final AtomicInteger pendingHandshakes;

  /// Whether the listener admits new connections, see [QuicListener#stopAccepting()]
  private final BooleanSupplier accepting;

  /// The connection, set when the handler is added
  private QuicChannel connection;

  private boolean pending;
  private ScheduledFuture<?> handshakeTimer;
  private SniCompletionEvent sni;

  private InetSocketAddress clientAddress;

  /// The peer of the last [QuicPathEvent.PeerMigrated], until its path is validated
  private InetSocketAddress migratedTo;

  /// The peer of the last [QuicPathEvent.Validated], for a migration that is reported after the
  /// validation of its path. Only the last one is kept: when the events of several paths
  /// interleave, the client keeps its previous, validated address, never an unvalidated one.
  private InetSocketAddress validated;

  private IpTraitsLookup tracedLookup;
  private InetAddress tracedAddress;
  private IpTraits traits;

  private int requestsLogged;
  private int openStreams;

  /// The id after the highest request stream admitted
  private long nextStreamId;

  /// The id of the GOAWAY sent, see [#goAway]: a stream with this id or a higher one is
  /// rejected; no limit before
  private long goAwayStreamId = Long.MAX_VALUE;

  /// @param pendingHandshakes the counter of the listener, shared by all its connections
  /// @param accepting whether the listener admits new connections
  QuicConnectionHandler(
      QuicConfig config,
      ProxyMetrics metrics,
      AtomicInteger pendingHandshakes,
      BooleanSupplier accepting) {
    this.config = config;
    this.metrics = metrics;
    this.pendingHandshakes = pendingHandshakes;
    this.accepting = accepting;
  }

  /// The handler of a QUIC connection, for the handlers of its streams
  static QuicConnectionHandler of(QuicChannel connection) {
    return connection.attr(CONNECTION).get();
  }

  // handshake

  /// Counts the handshake as pending, or closes the connection if too many are pending already
  @Override
  public void handlerAdded(ChannelHandlerContext ctx) {
    connection = (QuicChannel) ctx.channel();
    connection.attr(CONNECTION).set(this);
    if (!accepting.getAsBoolean()) {
      count(HandshakeOutcome.REJECTED_SHUTDOWN);
      connection.close();
      return;
    }
    if (pendingHandshakes.get() >= config.maxPendingHandshakes()) {
      count(HandshakeOutcome.REJECTED_LIMIT);
      connection.close();
      return;
    }
    pending = true;
    pendingHandshakes.incrementAndGet();
    metrics.quicHandshakesPending.inc();
    // the codec sets it from the first packet, the one the handshake answers
    clientAddress = (InetSocketAddress) connection.remoteSocketAddress();
    handshakeTimer =
        ctx.executor()
            .schedule(
                () -> endPending(ctx, HandshakeOutcome.TIMEOUT),
                config.handshakeTimeoutSeconds(),
                TimeUnit.SECONDS);
  }

  /// The handshake is complete, Netty's QUIC codec activates a connection only then
  @Override
  public void channelActive(ChannelHandlerContext ctx) throws Exception {
    endPending(ctx, HandshakeOutcome.COMPLETED);
    super.channelActive(ctx);
  }

  /// A failed handshake ends with the unregistration, the connection never became active
  @Override
  public void channelUnregistered(ChannelHandlerContext ctx) throws Exception {
    endPending(ctx, HandshakeOutcome.FAILED);
    super.channelUnregistered(ctx);
  }

  /// Ends the pending state once: counts the outcome and closes the connection unless the
  /// handshake completed. A helper of the handshake events and the timer.
  private void endPending(ChannelHandlerContext ctx, HandshakeOutcome outcome) {
    if (!pending) {
      return;
    }
    pending = false;
    pendingHandshakes.decrementAndGet();
    metrics.quicHandshakesPending.dec();
    handshakeTimer.cancel(false);
    count(outcome);
    if (outcome != HandshakeOutcome.COMPLETED) {
      ctx.close();
    }
  }

  private void count(HandshakeOutcome outcome) {
    metrics.quicHandshakes.labelValues(outcome.label).inc();
  }

  // events: server name, paths, shutdown

  @Override
  public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
    switch (evt) {
      case SniCompletionEvent event -> sni = event;
      case QuicPathEvent.Validated event -> {
        validated = reportedPeer(event.remote(), connection.remoteSocketAddress());
        movePeer(validated, migratedTo);
      }
      case QuicPathEvent.PeerMigrated event -> {
        migratedTo = reportedPeer(event.remote(), connection.remoteSocketAddress());
        movePeer(migratedTo, validated);
      }
      case TrackIngressConnectionsHandler.ShutdownEvent ignored -> goAway(ctx);
      default -> {}
    }
    super.userEventTriggered(ctx, evt);
  }

  /// Moves the client to `peer` once the migration and the validation of its path were both
  /// reported, a helper of the path events
  ///
  /// @param peer the peer of the event, `null` if it could not be matched, see [#reportedPeer]
  /// @param other the peer of the other kind of event
  private void movePeer(InetSocketAddress peer, InetSocketAddress other) {
    if (peer != null && peer.equals(other)) {
      clientAddress = peer;
    }
  }

  /// The peer of a path event with its real port. Netty 4.2.21 writes the port into the
  /// `sockaddr` it passes to quiche in the native byte order (`SockaddrIn.setIPv4` puts a short
  /// into a buffer of `Quiche.allocateNativeOrder`), so on a little-endian machine quiche holds
  /// and reports it with its bytes swapped; the IP address is right. Netty reads the addresses of
  /// the datagrams back the same way, so the address of the connection is right. A path event is
  /// handled right after the datagram that caused it, so the connection's address is the event's
  /// peer: it is taken if it matches the event's peer with the port in either byte order, which
  /// stays right once Netty is fixed. See `doc/design/quic-http3.md`.
  ///
  /// @param current the address of the connection, the sender of the last datagram
  /// @return `current`, or `null` if it is not the reported peer: the event is then ignored and
  ///   the client keeps its validated address
  static InetSocketAddress reportedPeer(InetSocketAddress reported, SocketAddress current) {
    if (current instanceof InetSocketAddress address
        && address.getAddress().equals(reported.getAddress())
        && (address.getPort() == reported.getPort()
            || address.getPort() == swapBytes(reported.getPort()))) {
      return address;
    }
    return null;
  }

  private static int swapBytes(int port) {
    return Short.toUnsignedInt(Short.reverseBytes((short) port));
  }

  /// Sends the GOAWAY that admits the streams opened so far, and closes the connection when none
  /// is open, a helper of the shutdown event
  private void goAway(ChannelHandlerContext ctx) {
    goAwayStreamId = nextStreamId;
    QuicStreamChannel control = Http3.getLocalControlStream(ctx.channel());
    if (control != null) {
      control.writeAndFlush(new DefaultHttp3GoAwayFrame(nextStreamId));
    }
    closeIfDrained();
  }

  // for the streams

  /// The TLS server name the client sent, `null` without one
  SniCompletionEvent sni() {
    return sni;
  }

  /// The client address of the connection, validated by QUIC, see the class doc
  InetSocketAddress clientAddress() {
    return clientAddress;
  }

  /// The traits of the client address, looked up again only when the IP address or the lookup,
  /// replaced by a reload, changed. A port change alone, e.g. a NAT rebinding, keeps them.
  IpTraits ipTraits(IpTraitsLookup lookup) throws Exception {
    InetAddress address = clientAddress.getAddress();
    if (lookup != tracedLookup || !address.equals(tracedAddress)) {
      traits = lookup.lookup(address);
      tracedLookup = lookup;
      tracedAddress = address;
    }
    return traits;
  }

  /// The requests of this connection logged so far, see [RequestLogInfo#connectionRequestCount()]
  int requestsLogged() {
    return requestsLogged;
  }

  /// Counts a logged request of a stream
  void requestLogged() {
    requestsLogged++;
  }

  /// Admits a new request stream, or rejects one whose id the GOAWAY excluded, RFC 9114 section
  /// 5.2. A stream with a lower id may still arrive after the GOAWAY, packets can be reordered. An
  /// admitted stream is tracked until it closes, so a draining connection closes after its last
  /// stream.
  ///
  /// @return `false` if the stream was rejected with `H3_REQUEST_REJECTED`
  boolean acceptStream(QuicStreamChannel stream) {
    if (stream.streamId() >= goAwayStreamId) {
      metrics.quicStreamsRejected.inc();
      stream.shutdown(H3_REQUEST_REJECTED);
      return false;
    }
    nextStreamId = Math.max(nextStreamId, stream.streamId() + STREAM_ID_STEP);
    openStreams++;
    stream
        .closeFuture()
        .addListener(
            future -> {
              openStreams--;
              closeIfDrained();
            });
    return true;
  }

  /// Closes the connection gracefully when it drains and no stream is open
  private void closeIfDrained() {
    if (goAwayStreamId != Long.MAX_VALUE && openStreams == 0) {
      connection.close(true, H3_NO_ERROR, Unpooled.EMPTY_BUFFER);
    }
  }
}
