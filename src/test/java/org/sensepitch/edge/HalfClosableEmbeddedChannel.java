package org.sensepitch.edge;

import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.socket.DuplexChannel;

/// An `EmbeddedChannel` that is a [DuplexChannel], as the socket channels of the listeners are,
/// so [LingeringClose] lingers on it instead of closing at once. [#shutdownOutput()] only records
/// the call: the test checks [#isOutputShutdown()], keeps writing inbound and reads what was
/// written before with `readOutbound`. The client's close, which closes a socket channel without
/// half-closure, is `close()`. The edge never shuts down the input alone, those methods refuse.
///
/// @author Jens Wilke
class HalfClosableEmbeddedChannel extends EmbeddedChannel implements DuplexChannel {

  private boolean outputShutdown;

  /// @param builder an `EmbeddedChannel.builder()` with the ticker and handlers of the test
  HalfClosableEmbeddedChannel(Builder builder) {
    super(builder);
  }

  @Override
  public boolean isOutputShutdown() {
    return outputShutdown;
  }

  @Override
  public ChannelFuture shutdownOutput() {
    return shutdownOutput(newPromise());
  }

  @Override
  public ChannelFuture shutdownOutput(ChannelPromise promise) {
    outputShutdown = true;
    return promise.setSuccess();
  }

  @Override
  public boolean isInputShutdown() {
    return false;
  }

  @Override
  public boolean isShutdown() {
    return false;
  }

  @Override
  public ChannelFuture shutdownInput() {
    throw new UnsupportedOperationException();
  }

  @Override
  public ChannelFuture shutdownInput(ChannelPromise promise) {
    throw new UnsupportedOperationException();
  }

  @Override
  public ChannelFuture shutdown() {
    throw new UnsupportedOperationException();
  }

  @Override
  public ChannelFuture shutdown(ChannelPromise promise) {
    throw new UnsupportedOperationException();
  }
}
