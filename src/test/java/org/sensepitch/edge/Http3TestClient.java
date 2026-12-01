package org.sensepitch.edge;

import static org.sensepitch.edge.TestingParameters.EVENT_TIMEOUT_SECONDS;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.handler.codec.http3.DefaultHttp3DataFrame;
import io.netty.handler.codec.http3.DefaultHttp3HeadersFrame;
import io.netty.handler.codec.http3.Http3;
import io.netty.handler.codec.http3.Http3ClientConnectionHandler;
import io.netty.handler.codec.http3.Http3DataFrame;
import io.netty.handler.codec.http3.Http3GoAwayFrame;
import io.netty.handler.codec.http3.Http3Headers;
import io.netty.handler.codec.http3.Http3HeadersFrame;
import io.netty.handler.codec.http3.Http3RequestStreamInboundHandler;
import io.netty.handler.codec.quic.QuicChannel;
import io.netty.handler.codec.quic.QuicSslContext;
import io.netty.handler.codec.quic.QuicSslContextBuilder;
import io.netty.handler.codec.quic.QuicStreamChannel;
import io.netty.handler.codec.quic.QuicStreamResetException;
import io.netty.handler.codec.quic.QuicStreamType;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.util.AttributeKey;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/// A minimal HTTP/3 client on Netty's QUIC codec, after Netty's `Http3ClientExample`, for the
/// tests of the QUIC listener. It trusts any certificate, the test certificates are self-signed;
/// [#serverCertificate(QuicChannel)] tells which one the server presented.
///
/// @author Jens Wilke
final class Http3TestClient implements AutoCloseable {

  /// The server name a connection sends, see [#connect(InetSocketAddress, String)]
  private static final AttributeKey<String> SERVER_NAME =
      AttributeKey.valueOf(Http3TestClient.class, "serverName");

  private final EventLoopGroup group =
      new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
  private final Channel datagram;

  /// The frames of the server's control stream that announce a shutdown
  final BlockingQueue<Http3GoAwayFrame> goAways = new LinkedBlockingQueue<>();

  /// A client that trusts any certificate
  Http3TestClient() throws InterruptedException {
    this(
        QuicSslContextBuilder.forClient()
            .trustManager(InsecureTrustManagerFactory.INSTANCE)
            .applicationProtocols(Http3.supportedApplicationProtocols())
            .build());
  }

  /// A client with its own TLS context, e.g. one that verifies the certificate
  Http3TestClient(QuicSslContext context) throws InterruptedException {
    ChannelHandler codec =
        Http3.newQuicClientCodecBuilder()
            .sslEngineProvider(
                quic -> {
                  String serverName = quic.attr(SERVER_NAME).get();
                  return serverName == null
                      ? context.newEngine(quic.alloc())
                      : context.newEngine(quic.alloc(), serverName, 443);
                })
            .maxIdleTimeout(EVENT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .initialMaxData(QuicListener.INITIAL_MAX_DATA)
            .initialMaxStreamDataBidirectionalLocal(QuicListener.INITIAL_MAX_STREAM_DATA)
            .build();
    datagram =
        new Bootstrap()
            .group(group)
            .channel(NioDatagramChannel.class)
            .handler(codec)
            .bind(new InetSocketAddress(Loopback.ADDRESS, 0))
            .sync()
            .channel();
  }

  /// Connects and completes the handshake
  ///
  /// @param serverName the TLS server name to send, `null` sends none
  QuicChannel connect(InetSocketAddress server, String serverName) throws Exception {
    return connectAsync(server, serverName).get(EVENT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
  }

  /// Starts a connection, the handshake completes the future
  ///
  /// @param serverName the TLS server name to send, `null` sends none
  Future<QuicChannel> connectAsync(InetSocketAddress server, String serverName) {
    return QuicChannel.newBootstrap(datagram)
        .attr(SERVER_NAME, serverName)
        .handler(
            new Http3ClientConnectionHandler(
                new ChannelInboundHandlerAdapter() {
                  @Override
                  public void channelRead(ChannelHandlerContext ctx, Object msg) {
                    if (msg instanceof Http3GoAwayFrame goAway) {
                      goAways.add(goAway);
                    }
                    ReferenceCountUtil.release(msg);
                  }
                },
                null,
                null,
                null,
                true))
        .remoteAddress(server)
        .connect();
  }

  /// The certificate the server presented on the connection
  static X509Certificate serverCertificate(QuicChannel connection) throws Exception {
    return (X509Certificate) connection.sslEngine().getSession().getPeerCertificates()[0];
  }

  /// Sends a request and completes when the response stream ended
  ///
  /// @param body the request body, `null` for none
  static CompletableFuture<Response> send(
      QuicChannel connection, String method, String authority, String path, String body)
      throws Exception {
    CompletableFuture<Response> response = new CompletableFuture<>();
    QuicStreamChannel stream =
        Http3.newRequestStream(connection, new ResponseCollector(response))
            .get(EVENT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    DefaultHttp3HeadersFrame headers = new DefaultHttp3HeadersFrame();
    headers.headers().method(method).path(path).authority(authority).scheme("https");
    if (body == null) {
      stream.writeAndFlush(headers).addListener(QuicStreamChannel.SHUTDOWN_OUTPUT);
    } else {
      stream.write(headers);
      ByteBuf content = Unpooled.copiedBuffer(body, StandardCharsets.UTF_8);
      stream
          .writeAndFlush(new DefaultHttp3DataFrame(content))
          .addListener(QuicStreamChannel.SHUTDOWN_OUTPUT);
    }
    return response;
  }

  /// Opens a plain QUIC stream, without HTTP/3, sends a byte and waits for the server to reset it
  ///
  /// @return the application error code of the reset
  static long resetCode(QuicChannel connection) throws Exception {
    CompletableFuture<Long> code = new CompletableFuture<>();
    QuicStreamChannel stream =
        connection
            .createStream(
                QuicStreamType.BIDIRECTIONAL,
                new ChannelInboundHandlerAdapter() {
                  @Override
                  public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                    if (cause instanceof QuicStreamResetException reset) {
                      code.complete(reset.applicationProtocolCode());
                    } else {
                      code.completeExceptionally(cause);
                    }
                  }

                  @Override
                  public void channelRead(ChannelHandlerContext ctx, Object msg) {
                    ReferenceCountUtil.release(msg);
                  }
                })
            .get(EVENT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    stream.writeAndFlush(Unpooled.wrappedBuffer(new byte[] {0}));
    return code.get(EVENT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
  }

  /// Sends the head of a request with a body and leaves the stream open, the body not sent
  static QuicStreamChannel sendHead(
      QuicChannel connection, String method, String authority, String path, int contentLength)
      throws Exception {
    QuicStreamChannel stream =
        Http3.newRequestStream(connection, new ResponseCollector(new CompletableFuture<>()))
            .get(EVENT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    DefaultHttp3HeadersFrame headers = new DefaultHttp3HeadersFrame();
    headers
        .headers()
        .method(method)
        .path(path)
        .authority(authority)
        .scheme("https")
        .setInt("content-length", contentLength);
    stream.writeAndFlush(headers).sync();
    return stream;
  }

  /// `GET` without a body
  static Response get(QuicChannel connection, String authority, String path) throws Exception {
    return send(connection, "GET", authority, path, null)
        .get(EVENT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
  }

  /// The response of a request stream: the headers, the pseudo header `:status` included
  record Response(Http3Headers headers, String body) {

    int status() {
      return Integer.parseInt(headers.status().toString());
    }
  }

  /// Collects the response of one request stream
  private static final class ResponseCollector extends Http3RequestStreamInboundHandler {

    private final CompletableFuture<Response> response;
    private final ByteArrayOutputStream body = new ByteArrayOutputStream();
    private Http3Headers headers;

    ResponseCollector(CompletableFuture<Response> response) {
      this.response = response;
    }

    @Override
    protected void channelRead(ChannelHandlerContext ctx, Http3HeadersFrame frame) {
      // an informational response is followed by the final one, the trailers are not kept
      if (headers == null || headers.status().charAt(0) == '1') {
        headers = frame.headers();
      }
      ReferenceCountUtil.release(frame);
    }

    @Override
    protected void channelRead(ChannelHandlerContext ctx, Http3DataFrame frame) {
      ByteBuf content = frame.content();
      byte[] bytes = new byte[content.readableBytes()];
      content.readBytes(bytes);
      body.writeBytes(bytes);
      ReferenceCountUtil.release(frame);
    }

    @Override
    protected void channelInputClosed(ChannelHandlerContext ctx) {
      response.complete(new Response(headers, body.toString(StandardCharsets.UTF_8)));
      ctx.close();
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
      response.completeExceptionally(new IllegalStateException("stream closed without response"));
      super.channelInactive(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
      response.completeExceptionally(cause);
      ctx.close();
    }
  }

  @Override
  public void close() {
    datagram.close().syncUninterruptibly();
    group.shutdownGracefully(0, 0, TimeUnit.SECONDS).syncUninterruptibly();
  }
}
