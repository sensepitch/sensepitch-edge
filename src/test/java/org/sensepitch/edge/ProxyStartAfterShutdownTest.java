package org.sensepitch.edge;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.sensepitch.edge.CompleteTest.COMMON_CONFIG;
import static org.sensepitch.edge.TestingParameters.EVENT_TIMEOUT_SECONDS;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;

/// [Proxy#start()] after [Proxy#shutdown()] binds nothing. Without that, a start that came second
/// would bind its listeners after the shutdown closed them and leave them open. The other order, a
/// shutdown while the start is binding, waits for the listeners and closes them, see
/// `Proxy.listenersBound`; [PlainHttpListenerIT] and [ProxyShutdownIT] run it on real ports.
///
/// @author Jens Wilke
class ProxyStartAfterShutdownTest {

  /// A start that bound its listeners would serve until the next shutdown and not return
  @Test
  void startAfterShutdownBindsNothingAndReturns() throws Exception {
    ProxyConfig config =
        COMMON_CONFIG.toBuilder()
            .listen(
                COMMON_CONFIG.listen().toBuilder()
                    .address("127.0.0.1")
                    .httpsPort(Loopback.freePort())
                    .build())
            .build();
    Proxy proxy = new Proxy(config, new RequestLogCapture());
    proxy.shutdown();
    CompletableFuture<Void> started =
        CompletableFuture.runAsync(
            () -> {
              try {
                proxy.start();
              } catch (Exception e) {
                throw new CompletionException(e);
              }
            });
    started.get(EVENT_TIMEOUT_SECONDS, SECONDS);
    assertThat(started).isCompleted();
  }
}
