package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;

import io.netty.handler.codec.http.HttpMethod;
import io.prometheus.metrics.model.registry.PrometheusRegistry;
import io.prometheus.metrics.model.snapshots.MetricSnapshot;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/// The label values of [ExposeRequestCountPerStatusCodeHandler] stay bounded whatever a client
/// sends.
///
/// @author Jens Wilke
class ExposeRequestCountPerStatusCodeHandlerTest {

  private static final String REQUEST_DURATION = "sensepitch_ingress_request_duration_seconds";

  /// Any token as method would be a new series; in the proxy [SanitizeHostHandler] replaces an
  /// unsupported method before, this handler bounds the label on its own
  @Test
  void unknownMethodsShareOneLabelValue() {
    ExposeRequestCountPerStatusCodeHandler handler = new ExposeRequestCountPerStatusCodeHandler();
    PrometheusRegistry registry = new PrometheusRegistry();
    handler.registerCollectors(registry::register);

    handler.logRequest(TestRequestLogInfo.of(HttpMethod.GET, 200));
    handler.logRequest(TestRequestLogInfo.of(HttpMethod.valueOf("FOO1"), 200));
    handler.logRequest(TestRequestLogInfo.of(HttpMethod.valueOf("FOO2"), 200));

    MetricSnapshot snapshot =
        new ScrapedMetrics(registry.scrape()).containsSnapshot(REQUEST_DURATION);
    Set<String> methods =
        snapshot.getDataPoints().stream()
            .map(point -> point.getLabels().get("method"))
            .collect(Collectors.toSet());
    assertThat(methods).containsExactlyInAnyOrder("GET", RequestLogFieldsWriter.OTHER_METHOD);
  }
}
