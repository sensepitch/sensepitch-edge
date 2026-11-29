# A type named for its data or with a borrowed noun

**Symptom:** a type is named for what it is made of rather than for its role, e.g. a plural of
the data it holds. Or a value type gets a generic noun taken from somewhere else, a fixture, a
library, another project, rather than the noun of the domain.

## Example

The crawler IP lists of a release are read into an object to look up addresses in. One list of
the release, the addresses one vendor's crawler uses, is its result:

```java
public interface CrawlerIpLists {
  KnownCrawlerLists.Feed bestMatch(InetAddress address);
}

public final class KnownCrawlerLists implements CrawlerIpLists {
  public record Feed(String vendor, String listName, int tier, List<String> types) { ... }
```

"Feed" came from the README of a test fixture. The release itself calls them lists
(`lists/<vendor>/<listname>.json`), and the code using the value asks which known crawler an
address belongs to.

## Why it hurts

- `CrawlerIpLists` says what is inside, not how to use it. That it is a lookup, like
  `IpTraitsLookup`, a reader learns only from the method.
- A borrowed noun says nothing to the code using the value. `IpTraits.crawler()` returning a
  `Feed` raises the question what a feed is in this code base.
- The noun spreads: variables (`feeds`, `prefixesByFeed`), docs ("the crawler feed of the
  client address"), the README. Each copy has to be renamed later.

## Instead

- Name a type for its role with the suffix the code base uses for it: the interface
  `KnownCrawlerIpLookup`, like `IpTraitsLookup` and `TrieIpLabelLookup`. Name an implementation
  for its source: `ReleasedListsKnownCrawlerIpLookup`.
- Name a value type with the domain noun, what it is to the code using it: `KnownCrawler`.
- Let variables and docs follow: `crawlers`, `prefixesByCrawler`, "the known crawler of the
  client address".

## Related

- `AGENTS.md`: "Keep class and method names descriptive and consistent with existing
  `*Config`, `*Handler`, and `*Lookup` patterns."
- [A value named for how it came about](value-named-for-its-origin.md), the sibling: a name from
  the process that produced a value.
- [An interface that returns a type of its
  implementation](interface-returning-its-implementation.md), the shape the example also had.
