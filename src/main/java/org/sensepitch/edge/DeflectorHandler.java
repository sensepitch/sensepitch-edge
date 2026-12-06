package org.sensepitch.edge;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import org.sensepitch.edge.ProxyMetrics.DeflectorOutcome;

/// The protection plugin of a [Deflector]: passes a request with a valid admission cookie or a
/// bypass, answers the challenge endpoints and sends the challenge otherwise. Counts requests by
/// outcome in [ProxyMetrics#deflectorRequestCounter], not those for the challenge's scripts and
/// styles, and every request from a known crawler address in [ProxyMetrics#crawlerRequestCounter].
/// The challenge delay of the requests for the page's stylesheet and script is observed in
/// [ProxyMetrics#challengeDelay].
///
/// @author Jens Wilke
public class DeflectorHandler implements ProtectionPlugin {

  private static final ProxyLogger LOG = ProxyLogger.get(DeflectorHandler.class);

  private final Deflector deflector;
  private final ProxyMetrics metrics;

  DeflectorHandler(Deflector deflector, ProxyMetrics metrics) {
    this.deflector = deflector;
    this.metrics = metrics;
  }

  @Override
  public boolean mightIntercept(HttpRequest request, ChannelHandlerContext ctx) {
    Deflector.AdmissionCheck admission = deflector.checkAdmissionCookie(request);
    boolean accepted = admission.accepted();
    boolean bypassed = !accepted && deflector.needsBypass(ctx, request);
    countCrawler(ctx, request, bypassed);
    if (accepted) {
      request.headers().set(Deflector.TRAFFIC_TYPE_HEADER, Deflector.TRAFFIC_HUMAN);
      metrics.countDeflectorRequest(request, DeflectorOutcome.PASSED);
      report(ctx, DeflectorOutcome.PASSED);
      return false;
    } else if (bypassed) {
      // a detected crawler has set bot already
      if (!request.headers().contains(Deflector.TRAFFIC_TYPE_HEADER)) {
        request.headers().set(Deflector.TRAFFIC_TYPE_HEADER, Deflector.TRAFFIC_UNKNOWN);
      }
      metrics.countDeflectorRequest(request, DeflectorOutcome.BYPASSED);
      report(ctx, DeflectorOutcome.BYPASSED);
      return false;
    } else if (!request.method().equals(HttpMethod.GET)) {
      // the challenge and its endpoints need GET only, other methods get no challenge page
      request.headers().set(Deflector.TRAFFIC_TYPE_HEADER, Deflector.TRAFFIC_UNKNOWN);
      metrics.countDeflectorRequest(request, DeflectorOutcome.METHOD_REJECTED);
      report(ctx, DeflectorOutcome.METHOD_REJECTED);
      FullHttpResponse response =
          new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.FORBIDDEN);
      response.headers().set(HttpHeaderNames.CONTENT_LENGTH, 0);
      response.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-store");
      ctx.writeAndFlush(response);
    } else if (request.uri().startsWith(Deflector.CHALLENGE_STEP_URL)) {
      // this is just for progress reporting and debugging
      request.headers().set(Deflector.TRAFFIC_TYPE_HEADER, Deflector.TRAFFIC_UNKNOWN);
      FullHttpResponse response =
          new DefaultFullHttpResponse(
              HttpVersion.HTTP_1_1, HttpResponseStatus.NO_CONTENT, Unpooled.EMPTY_BUFFER);
      // Prevent caching
      response
          .headers()
          .set(HttpHeaderNames.CACHE_CONTROL, "no-store, no-cache, must-revalidate, max-age=0");
      response.headers().set(HttpHeaderNames.PRAGMA, "no-cache");
      response.headers().set(HttpHeaderNames.EXPIRES, "0");
      ctx.writeAndFlush(response);
    } else if (request.uri().startsWith(Deflector.CHALLENGE_RESOURCES_URL)) {
      request.headers().set(Deflector.TRAFFIC_TYPE_HEADER, Deflector.TRAFFIC_UNKNOWN);
      Deflector.ChallengeDelay delay = deflector.outputChallengeResources(ctx, request);
      if (delay != null) {
        metrics.observeChallengeDelay(request, delay.file(), delay.millis());
      }
    } else if (request.uri().startsWith(Deflector.CHALLENGE_ANSWER_URL)) {
      request.headers().set(Deflector.TRAFFIC_TYPE_HEADER, Deflector.TRAFFIC_HUMAN);
      // reported before responding, the exchange is logged when the response is written
      Deflector.CorrectAnswer answer = deflector.verifyChallengeAnswer(request);
      DeflectorOutcome outcome =
          answer != null ? DeflectorOutcome.ANSWER_ACCEPTED : DeflectorOutcome.ANSWER_REJECTED;
      metrics.countDeflectorRequest(request, outcome);
      report(ctx, outcome);
      deflector.respondToChallengeAnswer(ctx, request, answer, admission);
    } else {
      request.headers().set(Deflector.TRAFFIC_TYPE_HEADER, Deflector.TRAFFIC_UNKNOWN);
      metrics.countDeflectorRequest(request, DeflectorOutcome.CHALLENGE_SENT);
      report(ctx, DeflectorOutcome.CHALLENGE_SENT);
      deflector.outputChallengeHtml(ctx, request, admission);
    }
    return true;
  }

  /// Counts a request from a known crawler address in [ProxyMetrics#crawlerRequestCounter], once
  /// per request. The list is the one of the connection, [IpTraitsHandler#ipTraits], it is
  /// admitted if it let the request bypass, see [ProxyMetrics#countCrawlerRequest].
  private void countCrawler(ChannelHandlerContext ctx, HttpRequest request, boolean bypassed) {
    KnownCrawler crawler = IpTraitsHandler.ipTraits(ctx.channel()).crawler();
    if (crawler == null) {
      return;
    }
    boolean admitted =
        bypassed
            && request
                .headers()
                .contains(BypassCheck.HEADER, BypassCheck.REASON_CRAWLER_IP_MATCH, false);
    metrics.countCrawlerRequest(request, crawler, admitted);
  }

  private static void report(ChannelHandlerContext ctx, DeflectorOutcome outcome) {
    RequestLoggingHandler requestLog = RequestLoggingHandler.find(ctx);
    if (requestLog != null) {
      requestLog.setProtectionOutcome(outcome);
    }
  }
}
