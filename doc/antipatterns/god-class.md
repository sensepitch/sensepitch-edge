# A God class: one class knows a detail of every component

**Symptom:** a class or record has a field, a constant or a branch for each of several other
components, each holding the same kind of detail of one of them: a URL, a file name, a timeout.
Often it has a `DEFAULT` or `PUBLIC` instance, a new component has to edit it as well, and it is
passed through constructors to wherever the components are built, frequently as a test seam.

## Example

The edge downloads two data sources into its scratch directory, the crawler release and the
IPinfo database. Each source is a record that downloads itself; a scheduler refreshes them. So
that a test could point every download at a server on loopback, the base URLs were collected in
one record of the scheduler:

```java
record Endpoints(URI knownCrawlers, URI ipInfo) {
  static final Endpoints PUBLIC =
      new Endpoints(URI.create("https://data.sensepitch.org/"), URI.create("https://ipinfo.io/"));
}

List<DownloadSource> sources(ProxyConfig config, ConfigFiles files) {
  ...
  sources.add(new KnownCrawlersDownload(crawlers, endpoints.knownCrawlers()));
  ...
  sources.add(new IpInfoDownload(path, files.secret(token), endpoints.ipInfo()));
}
```

The proxy creates the scheduler, so it got a constructor that takes `Endpoints`, for tests only.
The scheduler also held the file name of each source and the rule for one of them, which the
configuration builder and the IP lookup called:

```java
static final String KNOWN_CRAWLERS_DIRECTORY = "known-crawlers";
static final String IP_INFO_FILE = "ipinfo_lite.mmdb";
static boolean isDefaultKnownCrawlersDirectory(Path directory, ProxyEnvironment environment) { ... }
```

## Why it hurts

- A component is not self-contained: to know where the crawler release comes from and where it
  goes, one reads the scheduler, not the source.
- A new component edits two places, its own class and the central one; the `PUBLIC` instance is a
  second list of the components that can drift from the first.
- The central object travels to where the components are built and drags its subject into
  classes that have nothing to do with it: the proxy got a parameter about download URLs.
- A test that wants to change one detail swaps the whole object.

## Instead

- The detail lives on its owner: a constant of the source, or the owner's configuration if
  operators need to change it.

  ```java
  record KnownCrawlersDownload(Path directory, URI baseUri) implements DownloadSource {
    static final URI RELEASE_URI = URI.create("https://data.sensepitch.org/");
    static final String DIRECTORY = "known-crawlers";

    static Optional<DownloadSource> of(IpLookupConfig lookup, Path scratchDirectory) { ... }
  }
  ```

- The central class depends on the interface and keeps at most the list of which components
  exist:

  ```java
  return Stream.of(
          KnownCrawlersDownload.of(config.ipLookup(), scratch),
          IpInfoDownload.of(config.ipLookup(), files))
      .flatMap(Optional::stream)
      .toList();
  ```

- A test sets the detail on the owner it builds (`new KnownCrawlersDownload(directory,
  server.knownCrawlersUri())`). A test of a higher level uses states that need no swap, e.g. the
  copies in place or a directory that cannot be written, and leaves the rest to the tests of the
  owner.

## Not this

A registry of the names of one namespace, e.g. the `Sp-` headers in `SensepitchHeaders` or the
log fields in `SensepitchLogFields` and `OtelLogFields`: the namespace is the owner, and seeing the
names together is what keeps them unique.

## Related

- `AGENTS.md`: "Write no code that is not needed".
- [Parallel collections for one concept](parallel-collections.md): one concept spread over two
  structures, here one detail of each component kept apart from it.
