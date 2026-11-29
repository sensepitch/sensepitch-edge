# An interface method named for how it is implemented

**Symptom:** a method of an interface whose name or doc describes how one implementation computes
the result: `best`, `first`, `cached`, `sorted`, `merged`, `fromTrie`. Its contract has words that
only make sense for that implementation.

## Example

The edge asks which known crawler an address belongs to:

```java
public interface KnownCrawlerIpLookup {

  /// @return the most relevant known crawler whose list holds `address`, the first in
  ///   [KnownCrawler#ORDER], or `null` if no list holds it
  KnownCrawler bestMatch(InetAddress address);
}
```

The release implementation looks the address up in lists that can overlap and returns the first
of its sorted matches. Its own public `lookup(InetAddress)` returned all of them.

## Why it hurts

- Every caller and every stub has to understand a ranking it cannot influence. A test lambda
  that returns one crawler for one address has no "best" to speak of.
- An implementation without overlapping lists, or with another ranking, makes the name wrong or
  has to imitate the detail.
- The implementation's helper takes the plain name (`lookup` returned the list), so the interface
  gets the decorated one, the reverse of what a reader expects.

## Instead

- Name the interface method for what the caller asks:

  ```java
  public interface KnownCrawlerIpLookup {

    /// @return the known crawler `address` belongs to, `null` if none
    KnownCrawler lookup(InetAddress address);
  }
  ```

- Document the how where it is decided, on the implementation:

  ```java
  /// The first of [#allMatches(InetAddress)]
  @Override
  public KnownCrawler lookup(InetAddress address) { ... }
  ```

  and the ranking on `KnownCrawler.ORDER`.
- Give the implementation's helpers other names, keep them out of the interface, and
  package-private when only tests need them: `allMatches(InetAddress)`.

## Related

- [A name that hides a second duty](name-hides-a-second-duty.md): name a method for what it does.
- [An interface that returns a type of its
  implementation](interface-returning-its-implementation.md), the other leak through the same
  interface.
- `AGENTS.md`: "Keep class and method names descriptive and consistent with existing
  `*Config`, `*Handler`, and `*Lookup` patterns."
