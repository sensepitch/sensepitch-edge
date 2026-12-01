package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;

import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http3.HttpConversionUtil;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/// The request of Netty's HTTP/3 codec as the request pipeline gets it, see
/// [Http3RequestNormalizer]. The input mimics the codec: `Transfer-Encoding: chunked` without
/// `Content-Length`, and its extension headers. Over the wire in [QuicListenerIT].
///
/// @author Jens Wilke
class Http3RequestNormalizerTest {

  private final EmbeddedChannel channel = new EmbeddedChannel(new Http3RequestNormalizer());

  @Test
  void requestWithoutBodyLosesTheChunkedMarker() {
    channel.writeInbound(fromCodec(false));
    assertThat((Object) channel.readInbound()).as("head is held").isNull();

    channel.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);

    HttpRequest request = channel.readInbound();
    assertThat(request.headers().contains(HttpHeaderNames.TRANSFER_ENCODING)).isFalse();
    assertThat(request.headers().contains(HttpConversionUtil.ExtensionHeaderNames.SCHEME.text()))
        .isFalse();
    assertThat(request.headers().contains(HttpConversionUtil.ExtensionHeaderNames.STREAM_ID.text()))
        .isFalse();
    assertThat((Object) channel.readInbound()).isSameAs(LastHttpContent.EMPTY_LAST_CONTENT);
  }

  @Test
  void requestWithBodyKeepsItChunked() {
    channel.writeInbound(fromCodec(false));

    channel.writeInbound(content("part"));

    HttpRequest request = channel.readInbound();
    assertThat(request.headers().get(HttpHeaderNames.TRANSFER_ENCODING))
        .isEqualTo(HttpHeaderValues.CHUNKED.toString());
    HttpContent part = channel.readInbound();
    assertThat(part.content().toString(StandardCharsets.US_ASCII)).isEqualTo("part");
    part.release();
  }

  /// The body may end with the last frame, the head is not held then
  @Test
  void bodyInTheLastContentKeepsItChunked() {
    channel.writeInbound(fromCodec(false));

    channel.writeInbound(new DefaultLastHttpContent(Unpooled.copiedBuffer("x".getBytes())));

    HttpRequest request = channel.readInbound();
    assertThat(request.headers().contains(HttpHeaderNames.TRANSFER_ENCODING)).isTrue();
    ((LastHttpContent) channel.readInbound()).release();
  }

  @Test
  void trailersKeepItChunked() {
    channel.writeInbound(fromCodec(false));
    LastHttpContent trailers = new DefaultLastHttpContent();
    trailers.trailingHeaders().set("x-checksum", "1");

    channel.writeInbound(trailers);

    HttpRequest request = channel.readInbound();
    assertThat(request.headers().contains(HttpHeaderNames.TRANSFER_ENCODING)).isTrue();
    assertThat((Object) channel.readInbound()).isSameAs(trailers);
  }

  @Test
  void requestWithLengthPassesAtOnce() {
    channel.writeInbound(fromCodec(true));

    HttpRequest request = channel.readInbound();
    assertThat(request.headers().get(HttpHeaderNames.CONTENT_LENGTH)).isEqualTo("4");
    assertThat(request.headers().contains(HttpConversionUtil.ExtensionHeaderNames.SCHEME.text()))
        .isFalse();
    channel.writeInbound(content("body"));
    ((HttpContent) channel.readInbound()).release();
  }

  /// A request head as `Http3FrameToHttpObjectCodec` creates it
  private static HttpRequest fromCodec(boolean withLength) {
    HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/");
    request.headers().set(HttpConversionUtil.ExtensionHeaderNames.SCHEME.text(), "https");
    request.headers().set(HttpConversionUtil.ExtensionHeaderNames.STREAM_ID.text(), "0");
    if (withLength) {
      request.headers().set(HttpHeaderNames.CONTENT_LENGTH, "4");
    } else {
      request.headers().set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
    }
    return request;
  }

  private static HttpContent content(String text) {
    return new DefaultHttpContent(Unpooled.copiedBuffer(text, StandardCharsets.US_ASCII));
  }
}
