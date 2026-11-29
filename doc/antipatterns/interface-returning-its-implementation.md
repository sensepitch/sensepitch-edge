# An interface that returns a type of its implementation

**Symptom:** an interface whose method returns or takes a type nested in its implementing class.
Its other implementations are a `NONE` lambda and lambdas in tests.

## Example

The IP lookup takes the crawler of an address from the lists of a release. Without configured
lists, no address is a crawler:

```java
public interface CrawlerIpLists {

  CrawlerIpLists NONE = address -> null;

  KnownCrawlerLists.Feed bestMatch(InetAddress address);
}

public final class KnownCrawlerLists implements CrawlerIpLists {

  public record Feed(String vendor, String listName, int tier, List<String> types) { ... }

  @Override
  public Feed bestMatch(InetAddress address) { ... }
}
```

## Why it hurts

- The abstraction depends on its implementation: nothing can implement or use the interface
  without the class it is meant to abstract from. It only looks like a seam.
- A stub in a test still needs the implementation class, to name the result.
- Two names for one thing (`CrawlerIpLists`, `KnownCrawlerLists`) spread into fields, parameters
  and docs, and neither says which one is the abstraction.

## Instead

- Move the result to a type of its own; then the interface stands on its own. Keep the empty
  instance as its constant, and name the implementation for what it reads:

  ```java
  public record KnownCrawler(String vendor, String listName, int tier, List<String> types) { ... }

  public interface KnownCrawlerIpLookup {

    KnownCrawlerIpLookup EMPTY = address -> null;

    KnownCrawler lookup(InetAddress address);
  }

  public final class ReleasedListsKnownCrawlerIpLookup implements KnownCrawlerIpLookup { ... }
  ```

- Tests of the consumers stub the interface with a lambda that returns a `KnownCrawler`; the
  implementation is tested on its own, against the release fixture:

  ```java
  static KnownCrawlerIpLookup knownCrawlerIpLookup() {
    InetAddress crawler = InetAddress.ofLiteral(CRAWLER_ADDRESS);
    return address -> address.equals(crawler) ? BOT : null;
  }
  ```

- Compare `IpTraitsLookup`: its result `IpTraits` belongs to none of its implementations.

## Related

- `AGENTS.md`: "Use named reusable constants for no-op implementations and immutable empty
  values."
- [A type named for its data or with a borrowed noun](type-named-for-its-data.md), the names the
  example also had.
- [An interface method named for how it is
  implemented](interface-method-named-for-its-implementation.md), the other leak through the same
  interface.
