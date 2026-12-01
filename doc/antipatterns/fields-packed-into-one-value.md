# Several fields packed into one value

**Symptom:** a header, log field or other string holds `key=value` pairs or positional fields,
with separators of its own. Building it needs an escaping scheme; reading it needs parsing
instructions in the docs.

## Example

The edge tells the upstream what it knows about the client address in one header, and logs the
same string in one request log field, `sensepitch.ip_traits`:

```text
Sp-Ip-Traits: asn=64496, country=DE, crawler=example-ai:user-fetcher:1:excluded:ai-search-crawler|example-search:crawler:1:admitted:search-engine-crawler
```

The crawler value has two more levels, `|` between lists and `:` between their fields, so each
text is form encoded:

```java
String wireValue() {
  StringJoiner fields = new StringJoiner(":");
  fields
      .add(encode(feed.vendor()))
      .add(encode(feed.listName()))
      .add(Integer.toString(feed.tier()))
      .add(admitted ? "admitted" : "excluded");
  feed.tags().forEach(tag -> fields.add(encode(tag)));
  return fields.toString();
}
```

The README then tells every upstream how to read it: "Split the value on `|` for feeds, then
split each feed on `:` …, decode vendor, list name and tags as UTF-8 form data".

## Why it hurts

- Every reader needs a parser: each upstream, each log query, each dashboard. A query cannot
  select on one property, e.g. the vendor, without string functions.
- The format needs escaping, reserved keys and rules for empty fields, each a source of bugs on
  both sides.
- Values duplicate others: country and ASN were also sent as `Sp-Country` and `Sp-Asn`.
- A change of one property changes the format, which breaks every consumer at once.

## Instead

- Give each property its own header and its own log field:

  ```text
  Sp-Crawler-Vendor: example-search
  Sp-Crawler-List: crawler
  Sp-Crawler-Tier: 1
  Sp-Crawler-Types: search-engine-crawler, seo-tool
  ```

  In the request log `sensepitch.crawler.vendor`, `.list`, `.tier` (a number) and `.types` (a
  string array).
- Use the list syntax HTTP already has, comma separated, for a list value.
- Validate the values where they enter, so none needs escaping: the names of a crawler list are
  checked when the release is read, and a release with a name that is not visible ASCII
  without whitespace, `,` or `/` is refused at load.

## Second example: a cookie with positional fields

The `admission0` history cookie holds the original admission token, a revisit count and a
signature, separated by `.`:

```text
admission0=XxzO000M2QihLfB9VLB46000UISkx1.1.ffe73e71...
```

The reader took the token as the first 30 characters, the length of the only token format then:

```java
int tokenEnd = DefaultAdmissionTokenGenerator.TOKEN_CHARS;
if (signatureStart <= tokenEnd + 1 || value.charAt(tokenEnd) != '.') {
  return null;
}
```

A second token format of another length broke it; the reader now takes the count and the tag from
the right. The cookie keeps its format, since it lives in browsers and a new one would drop every
history. A new cookie would carry each field in its own cookie, or a fixed-width layout whose
length is checked as a whole.

## Related

- `AGENTS.md`: "Treat network input as untrusted. Keep validation and resource cleanup".
- [A lookup result that carries its consumer's decision](result-carries-the-consumers-decision.md),
  the `admitted`/`excluded` part of the same value.
