package org.sensepitch.edge;

import io.prometheus.metrics.core.metrics.Counter;
import io.prometheus.metrics.core.metrics.Histogram;
import io.prometheus.metrics.model.registry.Collector;
import io.prometheus.metrics.model.snapshots.Unit;
import java.util.function.Consumer;

/// The request metrics taken from the request log record: durations and sizes by ingress, the
/// traffic type by country. Every label value is bounded: the ingress by the known hosts; the
/// method by the known methods, any other is `_OTHER`, a second bound behind [SanitizeHostHandler],
/// which replaces an unsupported method of the request before it reaches the request log; the
/// status code to 99..600; the traffic type and the country are the edge's own values.
///
/// @author Jens Wilke
public class ExposeRequestCountPerStatusCodeHandler implements HasMultipleMetrics, RequestLogger {

  private final Histogram requestDuration =
      Histogram.builder()
          .name("sensepitch_ingress_request_duration_seconds")
          .help(
              "HTTP total duration of the request from established connection to response received")
          .unit(Unit.SECONDS)
          .labelNames("ingress", "method", "status_code")
          .classicExponentialUpperBounds(0.002, 2.0, 14)
          .build();

  private final Histogram responseTime =
      Histogram.builder()
          .name("sensepitch_ingress_response_duration_seconds")
          .help(
              "HTTP request response duration in seconds, from request received to first byte "
                  + "of response, not effected by client connectivity")
          .unit(Unit.SECONDS)
          .labelNames("ingress", "method", "status_code")
          .classicExponentialUpperBounds(0.002, 2.0, 14)
          .build();

  private final Histogram responseSize =
      Histogram.builder()
          .name("sensepitch_ingress_response_size_bytes")
          .help("Bytes of HTTP response traffic sent")
          .unit(Unit.BYTES)
          .labelNames("ingress")
          .classicExponentialUpperBounds(256, 2.0, 14)
          .build();

  private final Histogram requestSize =
      Histogram.builder()
          .name("sensepitch_ingress_request_size_bytes")
          .help("Bytes of HTTP request traffic received")
          .unit(Unit.BYTES)
          .labelNames("ingress")
          .classicExponentialUpperBounds(64, 2.0, 14)
          .build();

  private final Counter requestFlavorCount =
      Counter.builder()
          .name("sensepitch_ingress_request_flavor_count")
          .labelNames("flavor", "country")
          .build();

  public ExposeRequestCountPerStatusCodeHandler() {}

  @Override
  public void registerCollectors(Consumer<Collector> consumer) {
    consumer.accept(requestDuration);
    consumer.accept(responseTime);
    consumer.accept(responseSize);
    consumer.accept(requestSize);
    consumer.accept(requestFlavorCount);
  }

  @Override
  public void logRequest(RequestLogInfo info) {
    String ingress = info.ingress();
    int statusCode = info.responseStatus().code();
    // timeout before request was received, ignore
    if (statusCode == 408 && info.method().equals(RequestLogInfo.NIL_METHOD)) {
      return;
    }
    if (statusCode < 100) {
      statusCode = 99;
    }
    if (statusCode >= 600) {
      statusCode = 600;
    }
    String method = RequestLogFieldsWriter.knownMethod(info.method().name());
    String[] labelValues = new String[] {ingress, method, statusCode + ""};
    requestDuration
        .labelValues(labelValues)
        .observe(Unit.nanosToSeconds(info.totalDurationNanos()));
    responseTime.labelValues(labelValues).observe(Unit.nanosToSeconds(info.responseTimeNanos()));
    requestSize.labelValues(ingress).observe(info.bytesReceived());
    responseSize.labelValues(ingress).observe(info.bytesSent());
    String country = info.country();
    if (country == null) {
      country = "unknown";
    }
    String flavor = info.trafficType();
    if (flavor == null) {
      flavor = "unknown";
    }
    requestFlavorCount.labelValues(flavor, country).inc();
  }
}
