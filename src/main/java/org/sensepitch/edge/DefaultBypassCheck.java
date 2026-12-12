package org.sensepitch.edge;

import io.netty.channel.Channel;
import io.netty.handler.codec.http.HttpRequest;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.HashMap;
import java.util.Map;

/// The `bypass` block of the deflector: the request is let through for a configured remote
/// address, then for a crawler, see [DetectCrawler], then for a configured URI. The crawler
/// detection is the deflector's only one, see [Deflector#detectCrawlerConfig].
///
/// @author Jens Wilke
public class DefaultBypassCheck implements BypassCheck {

  private static final ProxyLogger LOG = ProxyLogger.get(DefaultBypassCheck.class);

  private final UriBypassMatch uriMatch;
  private final Map<String, BypassCheck> remoteAddressMap = new HashMap<>();
  private final DetectCrawler detectCrawler;

  /// With the crawler detection of `cfg.detectCrawler()`, or the defaults if it is not set
  public DefaultBypassCheck(BypassConfig cfg) {
    this(
        cfg,
        new DetectCrawler(
            cfg.detectCrawler() != null
                ? cfg.detectCrawler()
                : DetectCrawlerConfig.builder().build()));
  }

  /// @param detectCrawler the one crawler detection of the deflector, see
  ///   [Deflector#detectCrawlerConfig]; `cfg.detectCrawler()` is not read
  public DefaultBypassCheck(BypassConfig cfg, DetectCrawler detectCrawler) {
    this.detectCrawler = detectCrawler;
    uriMatch = new UriBypassMatch(cfg.uris(), cfg.uriRegexps());
    if (cfg.remotes() != null) {
      for (String remote : cfg.remotes()) {
        try {
          InetAddress addr = InetAddress.getByName(remote);
          remoteAddressMap.put(addr.getHostAddress(), BypassCheck.CONFIG_IP_MATCH_BYPASS);
        } catch (UnknownHostException e) {
          // only report error, if there is a temporary DNS problem when we start,
          // we still want to start
          LOG.error("Cannot resolve bypass remote " + remote, e);
        }
      }
    }
  }

  @Override
  public boolean allowBypass(Channel channel, HttpRequest request) {
    if (ClientConnection.remoteAddress(channel) instanceof InetSocketAddress addr) {
      String remoteHost = addr.getAddress().getHostAddress();
      BypassCheck remoteCheck = remoteAddressMap.get(remoteHost);
      if (remoteCheck != null) {
        return remoteCheck.allowBypass(channel, request);
      }
    }
    if (detectCrawler.allowBypass(channel, request)) {
      return true;
    }
    return uriMatch.matches(request.uri())
        && BypassCheck.CONFIG_URI_MATCH_BYPASS.allowBypass(channel, request);
  }
}
