package org.sensepitch.edge;

import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.netty.channel.Channel;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpRequest;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/// Lets known crawlers bypass the protection, by the known crawler of the client address or by
/// a `User-Agent` entry. Both are a [KnownCrawler] with a tier and types, admitted by one rule: a
/// tier of at most `admittedTierLevel` and none of the `excludeTypes`, see [DetectCrawlerConfig].
/// A request without a `User-Agent` is never let through, also from a crawler address: real
/// crawlers send one, a request without it is suspicious. A deflector has one, see
/// [Deflector#detectCrawlerConfig]. See `doc/design/crawler-detection.md`.
///
/// The address is checked first: the most relevant list it matches, [IpTraits#crawler()], taken
/// from the connection, see [IpTraitsHandler#ipTraits(Channel)], never from a request header. If
/// it is admitted, the request is bypassed with [CrawlerMatch#IP]: the address is the stronger
/// evidence, anyone can set a `User-Agent`. Otherwise the first `User-Agent` entry that matches
/// decides, admitted or not, in this order:
///
/// - exact: the complete `User-Agent`, [CrawlerMatch#UA_EXACT]
/// - prefix: the longest prefix, [CrawlerMatch#UA_PREFIX]
/// - fragment: contained, only tried if the `User-Agent` contains
///   [CrawlerAgent#FRAGMENT_SEQUENCE], so an ordinary browser costs a string search,
///   [CrawlerMatch#UA_FRAGMENT]
/// - regexp: found in the `User-Agent`, [CrawlerMatch#UA_REGEXP]
///
/// Fragments and regexps are tried in [KnownCrawler#ORDER], the most relevant entry first. An
/// entry with a [CrawlerAgent#requireAsn()] matches only if the ASN of the client address, from
/// the connection like its crawler, is known and equal; otherwise the search goes on as if the
/// entry did not exist, with the next way to match.
///
/// The request carries one crawler in the `Sp-Crawler-*` headers, for the upstream, the request
/// log and the count of [DeflectorHandler]: [IpTraitsHandler] sets those of the address, and they
/// are replaced by the entry that lets the request through, or by the matched entry if the
/// address has no crawler.
///
/// The entries are read from a directory with one file per entry, `<operator>/<bot>.yaml`,
/// see [CrawlerAgent]: the built-in list, the resource directory [#BUILTIN_DIRECTORY], and the
/// one of [DetectCrawlerConfig#crawlerDirectory()], whose entries replace built-in ones of the
/// same crawler operator and bot. Every other file in the directory is an error, so a misplaced entry
/// does not go unnoticed, and two entries matching the same way with the same value are an error.
/// The built-in list leaves out the crawlers of the Sensepitch Known Crawlers release, they are
/// recognized by their address.
///
/// @author Jens Wilke
public class DetectCrawler implements BypassCheck {

  /// The resource directory of the built-in list
  static final String BUILTIN_DIRECTORY = "crawlers";

  /// The file name suffix of an entry
  static final String FILE_SUFFIX = ".yaml";

  /// Reads one entry, rejects unknown keys
  private static final ObjectReader ENTRY_READER = new YAMLMapper().readerFor(CrawlerAgent.class);

  private final Map<String, IndexedEntry> agentToEntry = new HashMap<>();
  private final PrefixTree<IndexedEntry> prefixes = new PrefixTree<>();
  private final Map<String, IndexedEntry> fragmentToEntry = new LinkedHashMap<>();
  private final List<RegexpEntry> regexps = new ArrayList<>();
  private final int admittedTierLevel;
  private final Set<String> excludeTypes;

  public DetectCrawler(DetectCrawlerConfig cfg) {
    admittedTierLevel = cfg.admittedTierLevel();
    excludeTypes = Set.copyOf(cfg.excludeTypes());
    Map<String, CrawlerAgent> entriesByName = new HashMap<>();
    try {
      if (!cfg.disableBuiltinDatabase()) {
        entriesByName.putAll(readBuiltin(codeSource()));
      }
      if (cfg.crawlerDirectory() != null) {
        entriesByName.putAll(readDirectory(Path.of(cfg.crawlerDirectory())));
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    index(entriesByName);
  }

  // matching

  @Override
  public boolean allowBypass(Channel channel, HttpRequest request) {
    String agent = request.headers().get(HttpHeaderNames.USER_AGENT);
    if (agent == null) {
      return false;
    }
    IpTraits traits = IpTraitsHandler.ipTraits(channel);
    KnownCrawler addressCrawler = traits.crawler();
    if (addressCrawler != null && isAdmitted(addressCrawler)) {
      bypass(request, CrawlerMatch.IP);
      return true;
    }
    AgentMatch match = matchAgent(agent, traits.asn());
    if (match == null) {
      return false;
    }
    if (isAdmitted(match.crawler())) {
      IpTraitsHandler.setCrawlerHeaders(request.headers(), match.crawler(), match.match());
      bypass(request, match.match());
      return true;
    }
    if (addressCrawler == null) {
      IpTraitsHandler.setCrawlerHeaders(request.headers(), match.crawler(), match.match());
    }
    return false;
  }

  /// The first entry matching `agent` from a client address with the autonomous system number
  /// `asn`, `-1` if unknown, in the order of the class doc, `null` if none; a helper of
  /// [#allowBypass]
  private AgentMatch matchAgent(String agent, long asn) {
    IndexedEntry entry = agentToEntry.get(agent);
    if (entry != null && entry.agent().acceptsAsn(asn)) {
      return new AgentMatch(entry.crawler(), CrawlerMatch.UA_EXACT);
    }
    entry = prefixes.lookup(agent);
    if (entry != null && entry.agent().acceptsAsn(asn)) {
      return new AgentMatch(entry.crawler(), CrawlerMatch.UA_PREFIX);
    }
    if (agent.contains(CrawlerAgent.FRAGMENT_SEQUENCE)) {
      for (Map.Entry<String, IndexedEntry> fragment : fragmentToEntry.entrySet()) {
        entry = fragment.getValue();
        if (agent.contains(fragment.getKey()) && entry.agent().acceptsAsn(asn)) {
          return new AgentMatch(entry.crawler(), CrawlerMatch.UA_FRAGMENT);
        }
      }
    }
    for (RegexpEntry regexp : regexps) {
      entry = regexp.entry();
      if (regexp.pattern().matcher(agent).find() && entry.agent().acceptsAsn(asn)) {
        return new AgentMatch(entry.crawler(), CrawlerMatch.UA_REGEXP);
      }
    }
    return null;
  }

  /// Records the bypass by `match` on the request, a helper of [#allowBypass]
  private static void bypass(HttpRequest request, CrawlerMatch match) {
    BypassCheck.setBypassReason(request, match.bypassReason);
    request.headers().set(Deflector.TRAFFIC_TYPE_HEADER, Deflector.TRAFFIC_BOT);
  }

  /// Whether a known crawler, of the address or of an entry, lets the request bypass
  private boolean isAdmitted(KnownCrawler crawler) {
    return crawler.tier() <= admittedTierLevel
        && Collections.disjoint(crawler.types(), excludeTypes);
  }

  /// The entry that matched a `User-Agent` and how, see [#matchAgent]
  private record AgentMatch(KnownCrawler crawler, CrawlerMatch match) {}

  /// An entry in the matchers: its crawler, reported and admitted, and the entry for its
  /// [CrawlerAgent#acceptsAsn]
  private record IndexedEntry(KnownCrawler crawler, CrawlerAgent agent) {}

  /// A compiled [CrawlerAgent#regexp()] and its entry
  private record RegexpEntry(Pattern pattern, IndexedEntry entry) {}

  // reading the lists

  /// The JAR or the class directory this class is loaded from, where the built-in list is
  private static Path codeSource() {
    return Path.of(
        URI.create(
            DetectCrawler.class.getProtectionDomain().getCodeSource().getLocation().toString()));
  }

  /// Reads the built-in list from the class directory, or from the JAR when deployed. The JAR is
  /// opened with [FileSystems#newFileSystem(Path)], which registers no file system, so
  /// constructions running at the same time do not collide.
  ///
  /// @param codeSource see [#codeSource()], a parameter for the test
  /// @return the entries by `<operator>/<bot>`, see [#readDirectory]
  static Map<String, CrawlerAgent> readBuiltin(Path codeSource) throws IOException {
    if (Files.isDirectory(codeSource)) {
      return readDirectory(codeSource.resolve(BUILTIN_DIRECTORY));
    }
    try (FileSystem jar = FileSystems.newFileSystem(codeSource)) {
      return readDirectory(jar.getPath("/", BUILTIN_DIRECTORY));
    }
  }

  /// Reads the entries `<operator>/<bot>.yaml` of a list
  ///
  /// @return the entries by `<operator>/<bot>`, the [KnownCrawler#name()] of their crawler
  /// @throws IllegalArgumentException for a file at another place, a name that is not a
  ///   [KnownCrawler#NAME] or an invalid entry, naming the file
  static Map<String, CrawlerAgent> readDirectory(Path directory) throws IOException {
    Map<String, CrawlerAgent> entriesByName = new HashMap<>();
    try (DirectoryStream<Path> operators = Files.newDirectoryStream(directory)) {
      for (Path operator : operators) {
        if (!Files.isDirectory(operator)) {
          throw misplaced(operator);
        }
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(operator)) {
          for (Path entry : entries) {
            String file = entry.getFileName().toString();
            if (!Files.isRegularFile(entry) || !file.endsWith(FILE_SUFFIX)) {
              throw misplaced(entry);
            }
            String name =
                checkName(operator.getFileName().toString(), entry)
                    + KnownCrawler.NAME_SEPARATOR
                    + checkName(file.substring(0, file.length() - FILE_SUFFIX.length()), entry);
            entriesByName.put(name, readEntry(entry));
          }
        }
      }
    }
    return entriesByName;
  }

  /// The error of [#readDirectory] for a file that is not an entry
  private static IllegalArgumentException misplaced(Path path) {
    return new IllegalArgumentException(
        "Not a crawler entry <operator>/<bot>" + FILE_SUFFIX + ": " + path);
  }

  /// Rejects a crawler operator or bot that cannot be reported as it is, see [KnownCrawler#NAME]; a
  /// helper of [#readDirectory]
  private static String checkName(String name, Path entry) {
    if (!KnownCrawler.NAME.matcher(name).matches()) {
      throw new IllegalArgumentException(
          "Crawler entry name '"
              + name
              + "' is not visible ASCII without whitespace, ',' or '/': "
              + entry);
    }
    return name;
  }

  /// Parses one file of [#readDirectory]
  private static CrawlerAgent readEntry(Path entry) throws IOException {
    try {
      return ENTRY_READER.readValue(Files.readAllBytes(entry));
    } catch (IOException | RuntimeException e) {
      throw new IllegalArgumentException("Error reading crawler entry " + entry, e);
    }
  }

  /// Builds the matchers from the entries read, the most relevant first, see [KnownCrawler#ORDER]
  ///
  /// @throws IllegalArgumentException for an invalid regexp, or a value two entries match the
  ///   same way with
  private void index(Map<String, CrawlerAgent> entriesByName) {
    List<Map.Entry<KnownCrawler, CrawlerAgent>> sorted = new ArrayList<>();
    entriesByName.forEach(
        (name, entry) -> {
          int separator = name.indexOf(KnownCrawler.NAME_SEPARATOR);
          sorted.add(
              Map.entry(
                  entry.crawler(name.substring(0, separator), name.substring(separator + 1)),
                  entry));
        });
    sorted.sort(Map.Entry.comparingByKey(KnownCrawler.ORDER));
    Map<String, IndexedEntry> regexpToEntry = new HashMap<>();
    for (Map.Entry<KnownCrawler, CrawlerAgent> item : sorted) {
      KnownCrawler crawler = item.getKey();
      CrawlerAgent entry = item.getValue();
      IndexedEntry indexed = new IndexedEntry(crawler, entry);
      if (entry.agent() != null) {
        unique("agent", entry.agent(), crawler, agentToEntry.putIfAbsent(entry.agent(), indexed));
      }
      if (entry.prefix() != null) {
        unique("prefix", entry.prefix(), crawler, prefixes.put(entry.prefix(), indexed));
      }
      if (entry.fragment() != null) {
        unique(
            "fragment",
            entry.fragment(),
            crawler,
            fragmentToEntry.putIfAbsent(entry.fragment(), indexed));
      }
      if (entry.regexp() != null) {
        unique(
            "regexp", entry.regexp(), crawler, regexpToEntry.putIfAbsent(entry.regexp(), indexed));
        regexps.add(new RegexpEntry(compile(entry.regexp(), crawler), indexed));
      }
    }
  }

  /// Rejects a value of `key` that `previous` already matches with, a helper of [#index]
  private static void unique(
      String key, String value, KnownCrawler crawler, IndexedEntry previous) {
    if (previous != null) {
      throw new IllegalArgumentException(
          "Crawler entries "
              + previous.crawler().name()
              + " and "
              + crawler.name()
              + " have the same "
              + key
              + ": "
              + value);
    }
  }

  /// Compiles the regexp of an entry, a helper of [#index]
  private static Pattern compile(String regexp, KnownCrawler crawler) {
    try {
      return Pattern.compile(regexp);
    } catch (RuntimeException e) {
      throw new IllegalArgumentException(
          "Crawler entry " + crawler.name() + " has an invalid regexp", e);
    }
  }
}
