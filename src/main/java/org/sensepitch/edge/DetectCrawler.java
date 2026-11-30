package org.sensepitch.edge;

import io.netty.channel.Channel;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpRequest;
import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;

/// Lets known crawlers bypass the protection, by the known crawler of the client address or by
/// their User-Agent. The address is checked first, so a request matching both is bypassed with
/// [#REASON_CRAWLER_IP_MATCH]: the address is the stronger evidence, anyone can set a User-Agent.
/// The list is the most relevant one the address matches, [IpTraits#crawler()], taken from the
/// connection, see [IpTraitsHandler#ipTraits(Channel)], never from a request header. It is
/// admitted if its tier is at most `admittedTierLevel` and it has none of the `excludeTypes`, see
/// [DetectCrawlerConfig]; a list that is not admitted grants no bypass, even if the address also
/// matches a less relevant list that would be. A request without a `User-Agent` is never let
/// through, also from a crawler address: real crawlers send one, a request without it is
/// suspicious. A deflector has one, see [Deflector#detectCrawlerConfig]. See
/// `doc/design/known-crawlers-draft.md`.
///
/// @author Jens Wilke
public class DetectCrawler implements BypassCheck {

  private static final String FRAGMENT_SEQUENCE = "http";
  private final Map<String, BypassCheck> agentMatch = new HashMap<>();
  private final Map<String, BypassCheck> fragmentAgentMatch = new HashMap<>();
  private final int admittedTierLevel;
  private final Set<String> excludeTypes;

  static final BypassCheck AGENT_MATCH_BYPASS =
      (ctx, request) -> {
        BypassCheck.setBypassReason(request, REASON_CRAWLER_AGENT_MATCH);
        return true;
      };

  static final BypassCheck FRAGMENT_AGENT_MATCH_BYPASS =
      (ctx, request) -> {
        BypassCheck.setBypassReason(request, REASON_CRAWLER_FRAGMENT_AGENT_MATCH);
        return true;
      };

  public DetectCrawler(DetectCrawlerConfig cfg) {
    admittedTierLevel = cfg.admittedTierLevel();
    excludeTypes = Set.copyOf(cfg.excludeTypes());
    if (!cfg.disableBuiltinDatabase()) {
      try {
        readTsv(this.getClass().getResourceAsStream("/crawlers.tsv"));
      } catch (IOException e) {
        throw new RuntimeException(e);
      }
    }
    if (cfg.crawlerTsv() != null) {
      try {
        readTsv((new FileInputStream(cfg.crawlerTsv())));
      } catch (IOException e) {
        throw new RuntimeException(e);
      }
    }
  }

  int readTsv(InputStream input) throws IOException {
    int count = 0;
    try (Reader in = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
      CSVFormat format =
          CSVFormat.TDF
              .builder()
              .setIgnoreEmptyLines(true)
              .setHeader()
              .setSkipHeaderRecord(true)
              .get();
      CSVParser parser = format.parse(in);
      for (CSVRecord record : parser) {
        try {
          String agent = record.get("agent-match");
          agentMatch.put(agent, AGENT_MATCH_BYPASS);
          String fragment = record.get("fragment-agent-match");
          if (fragment != null && !fragment.isEmpty()) {
            if (!fragment.contains(FRAGMENT_SEQUENCE)) {
              throw new IllegalArgumentException("fragment must contain " + FRAGMENT_SEQUENCE);
            }
            fragmentAgentMatch.put(fragment, FRAGMENT_AGENT_MATCH_BYPASS);
          }
          count++;
        } catch (Exception e) {
          throw new RuntimeException("Error reading TSV row " + count, e);
        }
      }
    }
    return count;
  }

  @Override
  public boolean allowBypass(Channel channel, HttpRequest request) {
    String agent = request.headers().get(HttpHeaderNames.USER_AGENT);
    if (agent == null) {
      return false;
    }
    KnownCrawler crawler = IpTraitsHandler.ipTraits(channel).crawler();
    if (crawler != null && isAdmitted(crawler)) {
      BypassCheck.setBypassReason(request, REASON_CRAWLER_IP_MATCH);
      request.headers().set(Deflector.TRAFFIC_TYPE_HEADER, Deflector.TRAFFIC_BOT);
      return true;
    }
    // UA match is after IP, so we log known IPs correctly and remove UAs that are covered via IPs
    BypassCheck bypassCheck = agentMatch.get(agent);
    if (bypassCheck != null && bypassCheck.allowBypass(channel, request)) {
      request.headers().set(Deflector.TRAFFIC_TYPE_HEADER, Deflector.TRAFFIC_BOT);
      return true;
    }
    // screen first to be faster for normal browsers
    if (!agent.contains(FRAGMENT_SEQUENCE)) {
      return false;
    }
    for (Map.Entry<String, BypassCheck> entry : fragmentAgentMatch.entrySet()) {
      if (agent.contains(entry.getKey()) && entry.getValue().allowBypass(channel, request)) {
        request.headers().set(Deflector.TRAFFIC_TYPE_HEADER, Deflector.TRAFFIC_BOT);
        return true;
      }
    }
    return false;
  }

  /// Whether the known crawler of the address lets the request bypass, the IP check of
  /// [#allowBypass]
  private boolean isAdmitted(KnownCrawler crawler) {
    return crawler.tier() <= admittedTierLevel
        && Collections.disjoint(crawler.types(), excludeTypes);
  }
}
