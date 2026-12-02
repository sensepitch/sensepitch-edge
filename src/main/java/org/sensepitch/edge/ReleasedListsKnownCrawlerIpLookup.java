package org.sensepitch.edge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/// The [KnownCrawlerIpLookup] over the crawler IP lists of the Sensepitch Known Crawlers release,
/// read from the tier zips in a directory, see [#read(Path, ConfigFiles)]. [#allMatches(InetAddress)] returns every
/// [KnownCrawler] whose list holds an address. The format is described in the README of
/// [sensepitch-known-crawlers](https://github.com/sensepitch/sensepitch-known-crawlers): each zip
/// has a `meta.json` with the format `version` and the `tier`, the prefixes of each list in
/// `lists/<vendor>/<listname>.json` and its description in `info/<vendor>/<listname>.json`.
/// The optional `tags` field in the description, the types of the list, must be an array of
/// strings.
///
/// Configured with [KnownCrawlersConfig], [#read(KnownCrawlersConfig, ConfigFiles)] gives the
/// lookup [CombinedIpTraitsLookup] takes [IpTraits#crawler()] from, see
/// [#lookup(InetAddress)]; without it, [KnownCrawlerIpLookup#EMPTY]. Whether the crawler is admitted is decided
/// later, by [DetectCrawler]. Immutable once read. The zips are
/// recorded as a listing of the directory, so [ConfigFileWatcher] reloads when a zip is added,
/// removed or replaced; the rebuilt IP lookup reads the directory again, and a reload whose read
/// fails is rejected, so the previous lists stay, and counted, see [EdgeState].
///
/// @author Jens Wilke
public final class ReleasedListsKnownCrawlerIpLookup implements KnownCrawlerIpLookup {

  /// The only archive format `version` of `meta.json` this reader understands
  static final int SUPPORTED_VERSION = 1;

  static final String ZIP_SUFFIX = ".zip";
  static final String META_ENTRY = "meta.json";
  static final String LISTS_DIRECTORY = "lists/";
  static final String INFO_DIRECTORY = "info/";
  static final String JSON_SUFFIX = ".json";

  /// A vendor, list name or type, see [#checkName]
  private static final Pattern NAME = Pattern.compile("[!-~&&[^,/]]+");

  private static final int IPV4_BITS = 32;
  private static final int IPV6_BITS = 128;

  /// The crawlers, the index is the label in [#trie]
  private final List<KnownCrawler> crawlers;

  private final TrieIpLabelLookup trie = new TrieIpLabelLookup();

  /// @param prefixesByCrawler the CIDR prefixes of each crawler, all with a length, see
  ///   [#withLength]
  private ReleasedListsKnownCrawlerIpLookup(Map<KnownCrawler, List<String>> prefixesByCrawler) {
    crawlers = List.copyOf(prefixesByCrawler.keySet());
    for (int i = 0; i < crawlers.size(); i++) {
      String label = Integer.toString(i);
      for (String cidr : prefixesByCrawler.get(crawlers.get(i))) {
        if (cidr.indexOf(':') < 0) {
          trie.insertIpv4(cidr, label);
        } else {
          trie.insertIpv6(cidr, label);
        }
      }
    }
  }

  /// Reads the configured directory, see [#read(Path, ConfigFiles)].
  ///
  /// @throws IOException if [#read(Path, ConfigFiles)] fails, or the directory holds no list, so a
  ///   configured directory that is empty or wrong refuses the start instead of detecting no
  ///   crawler
  public static ReleasedListsKnownCrawlerIpLookup read(
      KnownCrawlersConfig config, ConfigFiles files) throws IOException {
    Path directory = Path.of(config.directory());
    ReleasedListsKnownCrawlerIpLookup lists = read(directory, files);
    if (lists.isEmpty()) {
      throw new IOException("No known crawler lists in " + directory + ", expected *" + ZIP_SUFFIX);
    }
    return lists;
  }

  /// Reads the crawler release downloaded into the default scratch directory, see
  /// [ScratchDownloads], which may not be there yet: a directory that does not exist, because the
  /// first download failed, gives no lists, see [#isEmpty()], like an empty one. The listing is
  /// recorded nevertheless, so the zips renamed into place later reload the configuration.
  ///
  /// @throws IOException as [#read(Path, ConfigFiles)] for a zip that is not valid
  static ReleasedListsKnownCrawlerIpLookup readDownloaded(Path directory, ConfigFiles files)
      throws IOException {
    try {
      return read(directory, files);
    } catch (NoSuchFileException e) {
      return new ReleasedListsKnownCrawlerIpLookup(Map.of());
    }
  }

  /// @return `true` if no list was read, so no address is a crawler
  boolean isEmpty() {
    return crawlers.isEmpty();
  }

  /// Reads every `*.zip` file in `directory`, in the order of the file names. Other files, e.g. a
  /// zip being written under a temporary name, are ignored, and an empty directory gives no
  /// lists. A list contained in several zips with the same tier and types is one crawler.
  ///
  /// @param files records the listing of the zips, see [ConfigFiles#list(Path, String)]
  /// @throws IOException if the directory cannot be listed, or a zip is broken, has no
  ///   `meta.json`, an unknown `version`, a list without `info` or an invalid prefix. The message
  ///   names the zip, so the operator can fix it.
  public static ReleasedListsKnownCrawlerIpLookup read(Path directory, ConfigFiles files)
      throws IOException {
    List<Path> zips = files.list(directory, ZIP_SUFFIX);
    ObjectMapper mapper = new ObjectMapper();
    Map<KnownCrawler, List<String>> prefixesByCrawler = new LinkedHashMap<>();
    for (Path zip : zips) {
      readZipFile(mapper, zip, prefixesByCrawler);
    }
    return new ReleasedListsKnownCrawlerIpLookup(prefixesByCrawler);
  }

  /// Reads one zip as [#read(Path, ConfigFiles)] does and drops the lists, so a downloaded zip is
  /// checked before it is renamed into the directory, see [KnownCrawlersDownload].
  ///
  /// @throws IOException as [#read(Path, ConfigFiles)] for a zip that is not valid
  static void check(Path zip) throws IOException {
    readZipFile(new ObjectMapper(), zip, new LinkedHashMap<>());
  }

  /// Adds the lists of one zip file, naming the file in the exception, for
  /// [#read(Path, ConfigFiles)] and [#check(Path)]
  private static void readZipFile(
      ObjectMapper mapper, Path zip, Map<KnownCrawler, List<String>> prefixesByCrawler)
      throws IOException {
    try (ZipFile zipFile = new ZipFile(zip.toFile())) {
      readZip(mapper, zipFile, prefixesByCrawler);
    } catch (IOException | RuntimeException e) {
      throw new IOException("Cannot read known crawler zip " + zip + ": " + e.getMessage(), e);
    }
  }

  /// Adds the lists of one zip, a helper of [#readZipFile]
  private static void readZip(
      ObjectMapper mapper, ZipFile zipFile, Map<KnownCrawler, List<String>> prefixesByCrawler)
      throws IOException {
    JsonNode meta = readJson(mapper, zipFile, META_ENTRY);
    if (meta == null) {
      throw new IOException("no " + META_ENTRY);
    }
    JsonNode version = meta.path("version");
    if (!version.isInt() || version.intValue() != SUPPORTED_VERSION) {
      throw new IOException(
          "unsupported " + META_ENTRY + " version " + version + ", expected " + SUPPORTED_VERSION);
    }
    JsonNode tierNode = meta.path("tier");
    if (!tierNode.isInt() || tierNode.intValue() < 1) {
      throw new IOException("invalid " + META_ENTRY + " tier " + tierNode);
    }
    int tier = tierNode.intValue();
    List<String> listEntries =
        zipFile.stream()
            .map(ZipEntry::getName)
            .filter(name -> name.startsWith(LISTS_DIRECTORY) && name.endsWith(JSON_SUFFIX))
            .toList();
    for (String listEntry : listEntries) {
      String infoEntry = INFO_DIRECTORY + listEntry.substring(LISTS_DIRECTORY.length());
      JsonNode info = readJson(mapper, zipFile, infoEntry);
      if (info == null) {
        throw new IOException("no " + infoEntry + " for " + listEntry);
      }
      KnownCrawler crawler =
          new KnownCrawler(
              requiredText(info, "vendor"),
              requiredText(info, "listname"),
              tier,
              readTypes(info, infoEntry));
      List<String> prefixes = prefixesByCrawler.computeIfAbsent(crawler, _ -> new ArrayList<>());
      for (JsonNode prefix : readJson(mapper, zipFile, listEntry).path("prefixes")) {
        if (prefix.has("ipv4Prefix")) {
          prefixes.add(withLength(prefix.get("ipv4Prefix").asText(), false));
        } else if (prefix.has("ipv6Prefix")) {
          prefixes.add(withLength(prefix.get("ipv6Prefix").asText(), true));
        }
      }
    }
  }

  /// Reads the optional types of a list, the `tags` field, in registry order for [#readZip].
  private static List<String> readTypes(JsonNode info, String infoEntry) throws IOException {
    JsonNode tags = info.get("tags");
    if (tags == null) {
      return List.of();
    }
    if (!tags.isArray()) {
      throw new IOException(infoEntry + ": tags must be an array of strings");
    }
    List<String> result = new ArrayList<>();
    for (JsonNode tag : tags) {
      if (!tag.isTextual()) {
        throw new IOException(infoEntry + ": tags contains a non-string element");
      }
      result.add(checkName("tags", tag.textValue()));
    }
    return result;
  }

  /// Parses a zip entry, a helper of [#readZip]
  ///
  /// @return `null` if the zip has no such entry
  private static JsonNode readJson(ObjectMapper mapper, ZipFile zipFile, String name)
      throws IOException {
    ZipEntry entry = zipFile.getEntry(name);
    if (entry == null) {
      return null;
    }
    try (InputStream in = zipFile.getInputStream(entry)) {
      return mapper.readTree(in);
    }
  }

  /// A mandatory text field of an `info` file, a helper of [#readZip]
  private static String requiredText(JsonNode info, String field) throws IOException {
    JsonNode value = info.path(field);
    if (!value.isTextual() || value.asText().isEmpty()) {
      throw new IOException("info without " + field + ": " + info);
    }
    return checkName(field, value.asText());
  }

  /// Rejects a vendor, list name or type that cannot be sent as it is: they go into upstream
  /// headers, a types header is comma separated and the plain text request log joins vendor and
  /// list name with [KnownCrawler#NAME_SEPARATOR], see [IpTraitsHandler]. Checked when the
  /// release is read, so a bad release is refused at load and not sent malformed with each
  /// request.
  private static String checkName(String field, String name) throws IOException {
    if (!NAME.matcher(name).matches()) {
      throw new IOException(
          field + " '" + name + "' is not visible ASCII without whitespace, ',' or '/'");
    }
    return name;
  }

  /// Validates a prefix and adds the host length to a single address, as the lists use both. A
  /// helper of [#readZip], so [IpTrie#insert] only sees prefixes it inserts: it would silently
  /// drop a length out of range, an IPv6 address in an IPv4 list, and a `/0`, which would match
  /// every address.
  ///
  /// @throws IllegalArgumentException if the prefix is invalid, [#read(Path, ConfigFiles)] reports
  ///   it with the zip
  static String withLength(String prefix, boolean ipv6) {
    int slash = prefix.indexOf('/');
    String literal = slash < 0 ? prefix : prefix.substring(0, slash);
    InetAddress address = InetAddress.ofLiteral(literal);
    if ((address instanceof Inet4Address) == ipv6) {
      throw new IllegalArgumentException(
          "prefix " + prefix + " is not an " + (ipv6 ? "IPv6" : "IPv4") + " address");
    }
    int bits = ipv6 ? IPV6_BITS : IPV4_BITS;
    if (slash < 0) {
      return prefix + "/" + bits;
    }
    int length = Integer.parseInt(prefix.substring(slash + 1));
    if (length < 1 || length > bits) {
      throw new IllegalArgumentException("prefix " + prefix + " has an invalid length");
    }
    return prefix;
  }

  /// The first of [#allMatches(InetAddress)]
  @Override
  public KnownCrawler lookup(InetAddress address) {
    List<KnownCrawler> matches = allMatches(address);
    return matches.isEmpty() ? null : matches.getFirst();
  }

  /// Every crawler whose list `address` is in, each once, in [KnownCrawler#ORDER]. The most
  /// relevant one comes first.
  ///
  /// @return an empty list if no list matches
  List<KnownCrawler> allMatches(InetAddress address) {
    byte[] bytes = address.getAddress();
    List<String> labels =
        bytes.length == IPV4_BITS / Byte.SIZE ? trie.lookupIpv4(bytes) : trie.lookupIpv6(bytes);
    if (labels == null) {
      return List.of();
    }
    return labels.stream()
        .distinct()
        .map(label -> crawlers.get(Integer.parseInt(label)))
        .sorted(KnownCrawler.ORDER)
        .toList();
  }
}
