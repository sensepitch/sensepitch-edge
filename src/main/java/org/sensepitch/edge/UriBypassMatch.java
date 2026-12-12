package org.sensepitch.edge;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/// The configured URIs of a bypass block, `uris` and `uriRegexps`, shared by the bypass of the
/// protection, [ProtectionBypass], and the one of the deflector, [DefaultBypassCheck], so both
/// blocks offer the same options.
///
/// - an entry of `uris` matches the request target exactly, with a trailing `*` as a prefix; a
///   leading `*` is refused, a suffix is expressed by a regexp
/// - a regexp of `uriRegexps` must match the whole path, the request target before `?`, as sent
///   (not decoded). A query does not prevent a match; the path is the one the upstream receives,
///   so an encoded character (`%2e`) does not match a pattern that does not allow `%`.
///
/// @author Jens Wilke
public class UriBypassMatch {

  /// Marks a prefix at the end of an entry of `uris`
  private static final String WILDCARD = "*";

  private static final char QUERY_START = '?';

  private final Set<String> exactUris = new HashSet<>();
  private final PrefixTree<Boolean> uriPrefixes = new PrefixTree<>();
  private final List<Pattern> pathPatterns;

  /// @param uris exact URIs and prefixes, may be `null`
  /// @param uriRegexps regular expressions for the path, may be `null`
  /// @throws UnsupportedOperationException if an entry of `uris` starts with `*`
  /// @throws java.util.regex.PatternSyntaxException if a regexp is invalid
  public UriBypassMatch(List<String> uris, List<String> uriRegexps) {
    if (uris != null) {
      for (String uri : uris) {
        if (uri.startsWith(WILDCARD)) {
          throw new UnsupportedOperationException(
              "URI suffix not supported, use uriRegexps: " + uri);
        } else if (uri.endsWith(WILDCARD)) {
          uriPrefixes.put(uri.substring(0, uri.length() - WILDCARD.length()), true);
        } else {
          exactUris.add(uri);
        }
      }
    }
    pathPatterns =
        uriRegexps == null ? List.of() : uriRegexps.stream().map(Pattern::compile).toList();
  }

  /// Whether the request target `uri` matches an exact URI, a prefix or a regexp
  public boolean matches(String uri) {
    if (exactUris.contains(uri) || uriPrefixes.lookup(uri) != null) {
      return true;
    }
    int queryStart = uri.indexOf(QUERY_START);
    String path = queryStart < 0 ? uri : uri.substring(0, queryStart);
    for (Pattern pattern : pathPatterns) {
      if (pattern.matcher(path).matches()) {
        return true;
      }
    }
    return false;
  }
}
