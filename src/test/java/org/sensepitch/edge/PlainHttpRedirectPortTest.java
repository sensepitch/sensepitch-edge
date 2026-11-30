package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/// The port of the redirect target on the plain HTTP listener, through the handlers of
/// [Proxy#addPlainHttpHandlers]: [ListenConfig#redirectHttpsPort()] when set, otherwise
/// [ListenConfig#httpsPort()]. The port-specific details of the `Location` header are in
/// [HttpToHttpsRedirectHandlerBDDTest].
///
/// @author Jens Wilke
class PlainHttpRedirectPortTest {

  Proxy proxy;
  EmbeddedChannel channel;

  @AfterEach
  void tearDown() {
    channel.finishAndReleaseAll();
    proxy.shutdown();
  }

  /// The chart's setup: the listener on container port 17443, published as 443 by the Service
  /// or a `hostPort`. The client must be sent to 443, which needs no port in the URL.
  @Test
  void publishedStandardPortIsOmitted() {
    assertThat(location(17443, 443, "/path?q=1"))
        .isEqualTo("Location: https://example.com/path?q=1");
  }

  @Test
  void publishedOtherPortIsUsed() {
    assertThat(location(17443, 8443, "/path")).isEqualTo("Location: https://example.com:8443/path");
  }

  /// `0`, the default, keeps the redirect to the listener's own port
  @Test
  void unsetRedirectPortUsesTheListenerPort() {
    assertThat(location(17443, 0, "/path")).isEqualTo("Location: https://example.com:17443/path");
    proxy.shutdown();
    channel.finishAndReleaseAll();
    assertThat(location(443, 0, "/path")).isEqualTo("Location: https://example.com/path");
  }

  /// The `Location` header of the response to a GET for `example.com` with this configuration
  private String location(int httpsPort, int redirectHttpsPort, String path) {
    ProxyConfig config =
        CompleteTest.COMMON_CONFIG.toBuilder()
            .listen(
                CompleteTest.COMMON_CONFIG.listen().toBuilder()
                    .httpsPort(httpsPort)
                    .redirectHttpsPort(redirectHttpsPort)
                    .build())
            .build();
    proxy = new Proxy(config, new RequestLogCapture());
    channel =
        new EmbeddedChannel(
            new ChannelInitializer<EmbeddedChannel>() {
              @Override
              protected void initChannel(EmbeddedChannel ch) {
                proxy.addPlainHttpHandlers(ch.pipeline());
              }
            });
    String request = "GET " + path + " HTTP/1.1\r\nHost: example.com:80\r\n\r\n";
    channel.writeInbound(Unpooled.copiedBuffer(request, StandardCharsets.US_ASCII));
    StringBuilder sb = new StringBuilder();
    ByteBuf buf;
    while ((buf = channel.readOutbound()) != null) {
      sb.append(buf.toString(StandardCharsets.US_ASCII));
      buf.release();
    }
    String response = sb.toString();
    assertThat(response).startsWith("HTTP/1.1 308 Permanent Redirect\r\n");
    assertThat(channel.isOpen()).isFalse();
    return response
        .lines()
        .filter(l -> l.startsWith("location:") || l.startsWith("Location:"))
        .findFirst()
        .map(l -> "Location:" + l.substring("location:".length()))
        .orElseThrow();
  }
}
