# A lookup result that carries its consumer's decision

**Symptom:** a lookup or parse result holds a verdict, `admitted`, `allowed`, `trusted`, that
depends on the configuration of the component that uses it. The verdict is passed on as a
derived flag next to the result.

## Example

The IP lookup finds the crawler lists an address is in. Whether such a crawler may bypass the
protection was decided right in the lookup, with a policy configured under
`ipLookup.knownCrawlers`:

```java
public record CrawlerMatch(Feed feed, boolean admitted) { ... }

private record Admitted(KnownCrawlerLists lists, int admittedTierLevel, Set<String> excludeTypes)
    implements CrawlerIpLists {

  public List<IpTraits.CrawlerMatch> matches(InetAddress address) {
    return lists.lookup(address).stream()
        .map(feed -> new IpTraits.CrawlerMatch(feed, isAdmitted(feed)))
        .toList();
  }
}
```

The handler then put the verdict on the channel as a separate flag, and the crawler detection
read it:

```java
static final AttributeKey<Boolean> ADMITTED_CRAWLER =
    AttributeKey.valueOf(IpTraitsHandler.class, "admittedCrawler");

ctx.channel().attr(ADMITTED_CRAWLER).set(ipTraits.isCrawler());

if (Boolean.TRUE.equals(channel.attr(IpTraitsHandler.ADMITTED_CRAWLER).get())) {
```

## Why it hurts

- The policy is configured and applied away from the component that acts on it. Changing the
  admission rebuilt the IP lookup and read the crawler zips again, although no address changed.
- The result cannot serve another consumer with another policy; each protection had to share
  one admission.
- The flag is a second, derived copy of the result with a third state, `null`, which every
  reader has to handle with `Boolean.TRUE.equals`.
- The verdict leaks into what is reported: `admitted` and `excluded` ended up in the upstream
  header, see [Several fields packed into one value](fields-packed-into-one-value.md).

## Instead

- Let the result hold facts only, and keep it once, with a named empty value:

  ```java
  public record IpTraits(long asn, String isoCountry, KnownCrawler crawler) {
    public static final IpTraits EMPTY = builder().build();
  }

  static final AttributeKey<IpTraits> IP_TRAITS =
      AttributeKey.valueOf(IpTraitsHandler.class, "ipTraits");

  static IpTraits ipTraits(Channel channel) {
    IpTraits traits = channel.attr(IP_TRAITS).get();
    return traits != null ? traits : IpTraits.EMPTY;
  }
  ```

- Let the consumer that acts on the verdict own the policy and its configuration
  (`detectCrawler.admittedTierLevel`, `detectCrawler.excludeTypes`):

  ```java
  KnownCrawler crawler = IpTraitsHandler.ipTraits(channel).crawler();
  if (crawler != null && isAdmitted(crawler)) {
  ```

## Related

- [One input read twice for two purposes](one-input-read-twice.md): one source, everything
  derived from it.
- `AGENTS.md`: "Use named reusable constants for no-op implementations and immutable empty
  values."
