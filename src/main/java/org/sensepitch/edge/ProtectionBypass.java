package org.sensepitch.edge;

import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.HttpRequest;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.HashMap;
import java.util.Map;

/// @author Jens Wilke
public class ProtectionBypass {

  private static final ProxyLogger LOG = ProxyLogger.get(ProtectionBypass.class);

  private final UriBypassMatch uriMatch;
  private final Map<String, Boolean> remoteAddressMap = new HashMap<>();

  public ProtectionBypass(ProtectionBypassConfig cfg) {
    uriMatch = new UriBypassMatch(cfg.uris(), cfg.uriRegexps());
    if (cfg.remotes() != null) {
      for (String remote : cfg.remotes()) {
        try {
          InetAddress addr = InetAddress.getByName(remote);
          remoteAddressMap.put(addr.getHostAddress(), true);
        } catch (UnknownHostException e) {
          LOG.error("Cannot resolve bypass remote " + remote, e);
        }
      }
    }
  }

  public boolean allowBypass(ChannelHandlerContext ctx, HttpRequest request) {
    if (ClientConnection.remoteAddress(ctx.channel()) instanceof InetSocketAddress addr) {
      String remoteHost = addr.getAddress().getHostAddress();
      if (remoteAddressMap.containsKey(remoteHost)) {
        BypassCheck.setBypassReason(request, BypassCheck.REASON_CONFIG_IP_MATCH);
        request.headers().set(Deflector.TRAFFIC_TYPE_HEADER, Deflector.TRAFFIC_UNKNOWN);
        return true;
      }
    }
    if (uriMatch.matches(request.uri())) {
      BypassCheck.setBypassReason(request, BypassCheck.REASON_CONFIG_URI_MATCH);
      request.headers().set(Deflector.TRAFFIC_TYPE_HEADER, Deflector.TRAFFIC_UNKNOWN);
      return true;
    }
    return false;
  }
}
