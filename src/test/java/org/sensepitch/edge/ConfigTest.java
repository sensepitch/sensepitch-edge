package org.sensepitch.edge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.*;

import java.io.StringReader;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.logging.log4j.LogManager;
import org.junit.jupiter.api.Test;
import org.sensepitch.edge.config.KeyInjector;
import org.sensepitch.edge.config.RecordConstructor;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;

/// @author Jens Wilke
public class ConfigTest {

  @Test
  public void readConfigFromEnvironmentTextList() throws Exception {
    Map<String, String> env = Map.of("XX_TEXTS", "/xy,special,123");
    AllFieldTypesConfig cfg =
        (AllFieldTypesConfig) EnvInjector.injectFromEnv("XX_", env, AllFieldTypesConfig.builder());
    assertEquals("[/xy, special, 123]", cfg.texts().toString());
  }

  @Test
  public void readConfigFromEnvironmentTextListSeparate() throws Exception {
    Map<String, String> env =
        Map.of(
            "XX_TEXTS_0", "/xy",
            "XX_TEXTS_1", "special");
    AllFieldTypesConfig cfg =
        (AllFieldTypesConfig) EnvInjector.injectFromEnv("XX_", env, AllFieldTypesConfig.builder());
    assertEquals("[/xy, special]", cfg.texts().toString());
  }

  @Test
  public void readConfigFromEnvironmentForSingleObject() throws Exception {
    Map<String, String> env =
        Map.of(
            "XX_NUMBER", "123",
            "XX_LONG_NUMBER", "5000000000",
            "XX_FLAG", "true",
            "XX_TEXT", "hello world");
    AllFieldTypesConfig cfg =
        (AllFieldTypesConfig) EnvInjector.injectFromEnv("XX_", env, AllFieldTypesConfig.builder());
    assertEquals(123, cfg.number());
    assertEquals(5_000_000_000L, cfg.longNumber());
    assertEquals(true, cfg.flag());
    assertEquals("hello world", cfg.text());
  }

  @Test
  public void readConfigFromEnvironmentNestedObject() throws Exception {
    Map<String, String> env = Map.of("XX_ALL_NUMBER", "123");
    NestedTestConfig cfg =
        (NestedTestConfig) EnvInjector.injectFromEnv("XX_", env, NestedTestConfig.builder());
    assertNotNull(cfg.all());
    assertNull(cfg.list());
    assertEquals(false, cfg.enable());
    assertEquals(123, cfg.all().number());
  }

  @Test
  public void testReadConfigFromEnvironmentForMultipleObjects() throws Exception {
    Map<String, String> env =
        Map.of(
            "XX_LIST_0_FLAG", "true",
            "XX_LIST_1_NUMBER", "234");
    NestedTestConfig cfg =
        (NestedTestConfig) EnvInjector.injectFromEnv("XX_", env, NestedTestConfig.builder());
    assertNotNull(cfg.list());
    assertEquals(true, cfg.list().get(0).flag());
    assertEquals(false, cfg.list().get(1).flag());
    assertEquals(234, cfg.list().get(1).number());
  }

  @Test
  public void readMap() throws Exception {
    Map<String, String> env =
        Map.of(
            "XX_MAP_0_KEY", "hello",
            "XX_MAP_0_NUMBER", "234");
    NestedTestConfig cfg =
        (NestedTestConfig) EnvInjector.injectFromEnv("XX_", env, NestedTestConfig.builder());
    assertThat(cfg.map()).isNotNull();
    assertThat(cfg.map().get("hello").number()).isEqualTo(234);
  }

  @Test
  public void readAllFieldTypesFromYaml() {
    String yaml =
        """
      number: 123
      longNumber: 5000000000
      flag: true
      text: hello world
      texts:
        - one
        - two
      list:
        - number: 123
        - number: 456
      map:
        first:
          number: 1001
        second:
          number: 1002
    """;
    Yaml parser = new Yaml();
    Node root = parser.compose(new StringReader(yaml));
    // printNode(root, 2);
    AllFieldTypesConfig obj = RecordConstructor.construct(AllFieldTypesConfig.class, root);
    assertThat(obj.number()).isEqualTo(123);
    assertThat(obj.longNumber()).isEqualTo(5_000_000_000L);
    assertThat(obj.flag()).isEqualTo(true);
    assertThat(obj.text()).isEqualTo("hello world");
    assertThat(obj.texts()).hasSize(2).first().isEqualTo("one");
    assertThat(obj.list()).hasSize(2);
    assertThat(obj.list().getFirst().number()).isEqualTo(123);
    assertThat(obj.map().get("second").number()).isEqualTo(1002);
  }

  /// A map of plain strings is read as numbered `KEY` and `VALUE` pairs; a key without its value
  /// is rejected instead of being dropped
  @Test
  public void readStringMapFromEnvironment() throws Exception {
    Map<String, String> env =
        Map.of(
            "XX_LABELS_0_KEY", "Authorization",
            "XX_LABELS_0_VALUE", "Bearer secret",
            "XX_LABELS_1_KEY", "VL-Stream-Fields",
            "XX_LABELS_1_VALUE", "service.name");
    AllFieldTypesConfig cfg =
        (AllFieldTypesConfig) EnvInjector.injectFromEnv("XX_", env, AllFieldTypesConfig.builder());
    assertThat(cfg.labels())
        .containsExactly(
            Map.entry("Authorization", "Bearer secret"),
            Map.entry("VL-Stream-Fields", "service.name"));
    Map<String, String> noValue = Map.of("XX_LABELS_0_KEY", "Authorization");
    assertThatThrownBy(
            () -> EnvInjector.injectFromEnv("XX_", noValue, AllFieldTypesConfig.builder()))
        .hasMessage("Missing env var XX_LABELS_0_VALUE");
  }

  /// A value the record rejects fails the loading, with the message of the record
  @Test
  public void valueRejectedByTheRecordFailsTheLoading() {
    Node root = new Yaml().compose(new StringReader("number: -1\n"));
    assertThatThrownBy(() -> RecordConstructor.construct(AllFieldTypesConfig.class, root))
        .rootCause()
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("number must be >= 0, was: -1");
  }

  /// The shutdown keys moved into `process.shutdown` on 2026-12-02, the old top level keys are
  /// refused, so an old configuration does not start with the defaults unnoticed
  @Test
  public void formerTopLevelShutdownKeyIsRefused() {
    assertThatThrownBy(() -> Main.parseConfig("shutdownTimeoutMillis: 10000\n"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("shutdownTimeoutMillis");
  }

  /// A value a nested record refuses names the record, the line of its mapping and the reason of
  /// the record, not the reflection that built it
  @Test
  public void nestedRecordRefusalNamesRecordLineAndReason() {
    assertThatThrownBy(
            () ->
                Main.parseConfig(
                    "process:\n  shutdown:\n    timeoutMillis: 10000\nlisten:\n  connection:\n"
                        + "    maxHeaderSize: 0\n"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Invalid ConnectionConfig in line 6: maxHeaderSize must be at least 1, was 0")
        .hasStackTraceContaining("ConnectionConfig.<init>")
        .hasMessageNotContaining("InvocationTargetException");
  }

  /// A refusal of the top level record names it with the line of the document. Only the record's
  /// own reason is in the message, never a value of the YAML, which may be a secret.
  @Test
  public void topLevelRecordRefusalContainsNoOtherValue() {
    Node root = new Yaml().compose(new StringReader("text: top-secret\nnumber: -1\n"));
    assertThatThrownBy(() -> RecordConstructor.construct(AllFieldTypesConfig.class, root))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Invalid AllFieldTypesConfig in line 1: number must be >= 0, was: -1")
        .hasMessageNotContaining("top-secret");
  }

  /// A value that cannot be read as the type of its key names the record, the line of the value
  /// and the key, never the value; and has no cause, whose message would repeat the value
  @Test
  public void unreadableValueNamesRecordLineAndKeyNotTheValue() {
    String record = "Invalid AllFieldTypesConfig in line 2: ";
    String intExpected = "must be a whole number from -2147483648 to 2147483647";
    assertRefused("text: x\nnumber: secret12\n", "secret12", record + "number " + intExpected);
    assertRefused("text: x\nnumber: 3000000000\n", "3000000000", record + "number " + intExpected);
    String longExpected = "must be a whole number from -9223372036854775808 to 9223372036854775807";
    assertRefused("text: x\nlongNumber: 5e9\n", "5e9", record + "longNumber " + longExpected);
    assertRefused(
        "text: x\nlongNumber: 99999999999999999999\n",
        "99999999999999999999",
        record + "longNumber " + longExpected);
    assertRefused(
        "text: x\nflag: secretly\n",
        "secretly",
        record + "flag must be one of yes, no, true, false, on, off");
  }

  /// A mapping or a sequence where a single value, a sequence or a mapping belongs is refused
  /// like an unreadable value, also for an element of a list and for a key
  @Test
  public void wronglyShapedValueNamesRecordLineAndKey() {
    assertRefused(
        "number: 1\ntext:\n  secret: s3cr3t\n",
        "s3cr3t",
        "Invalid AllFieldTypesConfig in line 3: text must be a single value, found a mapping");
    assertRefused(
        "texts:\n  - one\n  - [s3cr3t]\n",
        "s3cr3t",
        "Invalid AllFieldTypesConfig in line 3: texts must be a single value, found a sequence");
    assertRefused(
        "number: 1\n? [s3cr3t]\n: 1\n",
        "s3cr3t",
        "Invalid AllFieldTypesConfig in line 2: a key must be a single value, found a sequence");
    assertRefused(
        "texts: s3cr3t\n",
        "s3cr3t",
        "Invalid AllFieldTypesConfig in line 1: texts must be a sequence");
    assertRefused(
        "labels: s3cr3t\n",
        "s3cr3t",
        "Invalid AllFieldTypesConfig in line 1: labels must be a mapping");
  }

  private static void assertRefused(String yaml, String value, String message) {
    Node root = new Yaml().compose(new StringReader(yaml));
    assertThatThrownBy(() -> RecordConstructor.construct(AllFieldTypesConfig.class, root))
        .isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessage(message)
        .hasNoCause()
        .hasMessageNotContaining(value);
  }

  /// The production loading names the nested record of the unreadable value
  @Test
  public void unreadableNumberInNestedRecord() {
    assertThatThrownBy(
            () ->
                Main.parseConfig(
                    "listen:\n  connection:\n    receiveTimeoutSeconds: 5\n"
                        + "    maxHeaderSize: 8k\n"))
        .isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "Invalid ConnectionConfig in line 4: maxHeaderSize must be a whole number from "
                + "-2147483648 to 2147483647")
        .hasNoCause();
  }

  /// A number in an environment variable that cannot be parsed names the variable, not the value
  @Test
  public void unreadableNumberInEnvironment() {
    assertThatThrownBy(
            () ->
                EnvInjector.injectFromEnv(
                    "XX_", Map.of("XX_NUMBER", "secret12"), AllFieldTypesConfig.builder()))
        .isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessage("Env var XX_NUMBER must be a whole number from -2147483648 to 2147483647")
        .hasNoCause();
    assertThatThrownBy(
            () ->
                EnvInjector.injectFromEnv(
                    "XX_", Map.of("XX_LONG_NUMBER", "5e9"), AllFieldTypesConfig.builder()))
        .isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "Env var XX_LONG_NUMBER must be a whole number from -9223372036854775808 to "
                + "9223372036854775807")
        .hasNoCause();
  }

  /// A flag in an environment variable takes the words of the YAML, in any case
  @Test
  public void flagWordsInEnvironment() throws Exception {
    for (String word : List.of("yes", "on", "TRUE", "True")) {
      assertThat(flagFromEnv(word)).as(word).isTrue();
    }
    for (String word : List.of("no", "off", "FALSE", "Off")) {
      assertThat(flagFromEnv(word)).as(word).isFalse();
    }
  }

  /// Any other word for a flag is refused, naming the variable, not the value; before 2026-12-14
  /// it was silently `false`
  @Test
  public void unreadableFlagInEnvironment() {
    for (String word : List.of("1", "enabled", "")) {
      assertThatThrownBy(() -> flagFromEnv(word))
          .as(word)
          .isExactlyInstanceOf(IllegalArgumentException.class)
          .hasMessage("Env var XX_FLAG must be one of yes, no, true, false, on, off")
          .hasNoCause();
    }
    assertThatThrownBy(() -> flagFromEnv("s3cr3t"))
        .isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessageNotContaining("s3cr3t");
  }

  private static boolean flagFromEnv(String word) throws Exception {
    return ((AllFieldTypesConfig)
            EnvInjector.injectFromEnv(
                "XX_", Map.of("XX_FLAG", word), AllFieldTypesConfig.builder()))
        .flag();
  }

  /// A record refusing a value set by an environment variable names the record and the prefix of
  /// its variables, at startup without a configuration file
  @Test
  public void environmentValueRefusedByTheRecord() {
    assertThatThrownBy(
            () ->
                EnvInjector.injectFromEnv(
                    "XX_", Map.of("XX_NUMBER", "-1"), AllFieldTypesConfig.builder()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Invalid AllFieldTypesConfig from XX_*: number must be >= 0, was: -1");
    Map<String, String> env = Map.of("SENSEPITCH_EDGE_LISTEN_CONNECTION_MAX_HEADER_SIZE", "0");
    assertThatThrownBy(
            () -> Main.Application.create(new String[0], env, new RequestLogCapture(), () -> {}))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "Invalid ConnectionConfig from SENSEPITCH_EDGE_LISTEN_CONNECTION_*: "
                + "maxHeaderSize must be at least 1, was 0");
  }

  /// A record refusing the key injected from its map entry names the record and the key
  @Test
  public void injectedKeyRefusedByTheRecord() {
    var map = new LinkedHashMap<String, TestWithKeyConfig>();
    map.put(TestWithKeyConfig.REFUSED_KEY, TestWithKeyConfig.builder().number(1).build());
    AllFieldTypesConfig obj = AllFieldTypesConfig.builder().map(map).build();
    assertThatThrownBy(() -> KeyInjector.injectAllMapKeys(obj))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Invalid TestWithKeyConfig of key refused: key refused is not allowed");
  }

  /// A record without a builder, which the loading cannot build
  public record NoBuilderConfig(int number) {}

  /// A failure of the reflection itself is no refusal of a value and keeps its cause
  @Test
  public void recordWithoutBuilderIsAReflectionFailure() {
    Node root = new Yaml().compose(new StringReader("number: 1\n"));
    assertThatThrownBy(() -> RecordConstructor.construct(NoBuilderConfig.class, root))
        .isExactlyInstanceOf(RuntimeException.class)
        .hasCauseInstanceOf(NoSuchMethodException.class);
  }

  /// A builder whose `build()` fails like a record without a message, or with an error
  public static class FailingBuilder {
    private final Throwable failure;

    FailingBuilder(Throwable failure) {
      this.failure = failure;
    }

    public Object build() throws Throwable {
      throw failure;
    }
  }

  /// A refusal without a message is named by its type; an error is no refusal and passed on
  @Test
  public void buildFailureWithoutMessageOrAsError() {
    assertThatThrownBy(
            () -> RecordConstructor.build(new FailingBuilder(new NullPointerException()), "Where"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Where: java.lang.NullPointerException");
    StackOverflowError error = new StackOverflowError();
    assertThatThrownBy(() -> RecordConstructor.build(new FailingBuilder(error), "Where"))
        .isInstanceOf(java.lang.reflect.InvocationTargetException.class)
        .hasCause(error);
  }

  @Test
  public void injectKey() {
    String yaml =
        """
      map:
        first:
          number: 1
        second:
          number: 2
    """;
    Yaml parser = new Yaml();
    Node root = parser.compose(new StringReader(yaml));
    // printNode(root, 2);
    AllFieldTypesConfig obj = RecordConstructor.construct(AllFieldTypesConfig.class, root);
    assertThat(obj.map().get("first").key()).isNull();
    obj = KeyInjector.injectAllMapKeys(obj);
    assertThat(obj.map().get("first").key()).isEqualTo("first");
    assertThat(obj.map().get("second").key()).isEqualTo("second");
  }

  /// A YAML key that looks like a number is a string map key, so it is injected as key
  @Test
  public void injectNumericYamlKey() {
    Node root = new Yaml().compose(new StringReader("map:\n  123:\n    number: 1\n"));
    AllFieldTypesConfig obj = RecordConstructor.construct(AllFieldTypesConfig.class, root);
    obj = KeyInjector.injectAllMapKeys(obj);
    assertThat(obj.map()).containsOnlyKeys("123");
    assertThat(obj.map().get("123").key()).isEqualTo("123");
  }

  /// A map entry without value stays `null`, there is no record to inject the key into
  @Test
  public void injectKeySkipsNullValue() {
    Map<String, TestWithKeyConfig> map = new LinkedHashMap<>();
    map.put("empty", null);
    AllFieldTypesConfig obj =
        KeyInjector.injectAllMapKeys(AllFieldTypesConfig.builder().map(map).build());
    assertThat(obj.map()).containsEntry("empty", null);
  }

  /// A map built in code with a key that is not a string is rejected, not left without key
  @Test
  public void injectKeyRejectsNonStringKey() {
    AllFieldTypesConfig obj = configWithRawMapKey(123);
    assertThatThrownBy(() -> KeyInjector.injectAllMapKeys(obj))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "Map key of AllFieldTypesConfig.map must be a string, was: 123 (java.lang.Integer)");
  }

  @Test
  public void injectKeyRejectsNullKey() {
    AllFieldTypesConfig obj = configWithRawMapKey(null);
    assertThatThrownBy(() -> KeyInjector.injectAllMapKeys(obj))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Map key of AllFieldTypesConfig.map must be a string, was: null");
  }

  /// Bypasses the generic map type, like a caller with a raw or unchecked map would
  @SuppressWarnings({"unchecked", "rawtypes"})
  private static AllFieldTypesConfig configWithRawMapKey(Object key) {
    Map raw = new LinkedHashMap<>();
    raw.put(key, TestWithKeyConfig.builder().number(1).build());
    return AllFieldTypesConfig.builder().map(raw).build();
  }

  /// Debugging aid, logs the YAML node tree
  void printNode(Node node, int indent) {
    var log = LogManager.getLogger(ConfigTest.class);
    String pad = " ".repeat(indent);
    if (node instanceof MappingNode m) {
      log.info(pad + "MappingNode:");
      for (NodeTuple tuple : m.getValue()) {
        printNode(tuple.getKeyNode(), indent + 2);
        printNode(tuple.getValueNode(), indent + 2);
      }
    } else if (node instanceof SequenceNode s) {
      log.info(pad + "SequenceNode:");
      for (Node item : s.getValue()) {
        printNode(item, indent + 2);
      }
    } else if (node instanceof ScalarNode sc) {
      log.info("{}ScalarNode: {} ({})", pad, sc.getValue(), sc.getTag());
    }
  }

  /// The keys of the connection pool removed in 2025 (`maxSize`, `idleTimeoutSeconds`) are not
  /// those of the current one, a configuration still setting them is rejected instead of silently
  /// ignored.
  @Test
  public void keyOfTheEarlierConnectionPoolIsRejected() {
    String yaml =
        """
        upstreams:
          shop:
            target: shop:8080
            connectionPool:
              maxSize: 10
        """;
    IllegalArgumentException ex =
        assertThrows(IllegalArgumentException.class, () -> Main.parseConfig(yaml));
    assertThat(ex).hasMessage("Unknown parameter in ConnectionPoolConfig in line 5: maxSize");
  }

  /// The head size limits of `listen.connection` default to Netty's values, also when only some
  /// keys are given, are read from YAML, and a value below 1 refuses the configuration.
  @Test
  public void headSizeLimitsOfTheConnection() {
    ConnectionConfig defaults =
        Main.parseConfig("listen:\n  connection:\n    receiveTimeoutSeconds: 5\n")
            .listen()
            .connection();
    assertEquals(4096, defaults.maxInitialLineLength());
    assertEquals(8192, defaults.maxHeaderSize());
    ConnectionConfig raised =
        Main.parseConfig(
                "listen:\n  connection:\n    maxInitialLineLength: 8000\n"
                    + "    maxHeaderSize: 16384\n")
            .listen()
            .connection();
    assertEquals(8000, raised.maxInitialLineLength());
    assertEquals(16384, raised.maxHeaderSize());
    assertThatThrownBy(() -> Main.parseConfig("listen:\n  connection:\n    maxHeaderSize: 0\n"))
        .rootCause()
        .hasMessage("maxHeaderSize must be at least 1, was 0");
    assertThatThrownBy(
            () -> Main.parseConfig("listen:\n  connection:\n    maxInitialLineLength: 0\n"))
        .rootCause()
        .hasMessage("maxInitialLineLength must be at least 1, was 0");
  }

  /// The body limit of `listen.connection` is off (`0`) by default, read from YAML, and a negative
  /// value refuses the configuration.
  @Test
  public void bodyLimitOfTheConnection() {
    assertEquals(
        0,
        Main.parseConfig("listen:\n  connection:\n    receiveTimeoutSeconds: 5\n")
            .listen()
            .connection()
            .maxRequestBodyBytes());
    assertEquals(
        10_000_000_000L,
        Main.parseConfig("listen:\n  connection:\n    maxRequestBodyBytes: 10000000000\n")
            .listen()
            .connection()
            .maxRequestBodyBytes());
    assertThatThrownBy(
            () -> Main.parseConfig("listen:\n  connection:\n    maxRequestBodyBytes: -1\n"))
        .rootCause()
        .hasMessage("maxRequestBodyBytes must be 0 (off) or positive, was -1");
  }

  /// The linger bounds of `listen.connection`: the defaults when the keys are left out, the keys
  /// from YAML, `0` accepted (off), a negative value refuses the configuration
  @Test
  public void lingerBoundsOfTheConnection() {
    ConnectionConfig defaults =
        Main.parseConfig("listen:\n  connection:\n    receiveTimeoutSeconds: 5\n")
            .listen()
            .connection();
    assertEquals(2, defaults.lingerIdleSeconds());
    assertEquals(10, defaults.lingerTotalSeconds());
    assertEquals(2097152, defaults.lingerMaxBytes());
    ConnectionConfig set =
        Main.parseConfig(
                "listen:\n  connection:\n    lingerIdleSeconds: 0\n"
                    + "    lingerTotalSeconds: 30\n    lingerMaxBytes: 10000000000\n")
            .listen()
            .connection();
    assertEquals(0, set.lingerIdleSeconds());
    assertEquals(30, set.lingerTotalSeconds());
    assertEquals(10_000_000_000L, set.lingerMaxBytes());
    for (String key : List.of("lingerIdleSeconds", "lingerTotalSeconds", "lingerMaxBytes")) {
      assertThatThrownBy(() -> Main.parseConfig("listen:\n  connection:\n    " + key + ": -1\n"))
          .rootCause()
          .hasMessage(key + " must be 0 (off) or positive, was -1");
    }
  }

  /// The minimum body rate: the defaults, the keys from YAML, negative values refused at load
  @Test
  public void bodyRateOfTheConnection() {
    ConnectionConfig defaults =
        Main.parseConfig("listen:\n  connection:\n    receiveTimeoutSeconds: 5\n")
            .listen()
            .connection();
    assertEquals(500, defaults.minReceiveBodyBytesPerSecond());
    assertEquals(20, defaults.receiveBodyGraceSeconds());
    ConnectionConfig set =
        Main.parseConfig(
                "listen:\n  connection:\n    minReceiveBodyBytesPerSecond: 0\n"
                    + "    receiveBodyGraceSeconds: 60\n")
            .listen()
            .connection();
    assertEquals(0, set.minReceiveBodyBytesPerSecond());
    assertEquals(60, set.receiveBodyGraceSeconds());
    assertThatThrownBy(
            () ->
                Main.parseConfig("listen:\n  connection:\n    minReceiveBodyBytesPerSecond: -1\n"))
        .rootCause()
        .hasMessage("minReceiveBodyBytesPerSecond must be 0 (off) or positive, was -1");
    assertThatThrownBy(
            () -> Main.parseConfig("listen:\n  connection:\n    receiveBodyGraceSeconds: -1\n"))
        .rootCause()
        .hasMessage("receiveBodyGraceSeconds must be 0 or positive, was -1");
  }

  /// A nested record starts from its `DEFAULT`, so the YAML only needs the values that differ.
  @Test
  public void nestedRecordStartsFromDefault() {
    ProxyConfig cfg = Main.parseConfig("listen:\n  httpsPort: 8443\n");
    assertEquals(8443, cfg.listen().httpsPort());
    assertEquals(ListenConfig.DEFAULT_BIND_ADDRESS, cfg.listen().address());
    assertEquals(ListenConfig.DEFAULT_HTTP_PORT, cfg.listen().httpPort());
  }

  /// `listen.redirectHttpsPort` is read from YAML; without the key the redirect uses `httpsPort`.
  /// A value outside the TCP port range is refused when the configuration is loaded.
  @Test
  public void redirectHttpsPort() {
    ListenConfig unset = Main.parseConfig("listen:\n  httpsPort: 17443\n").listen();
    assertEquals(0, unset.redirectHttpsPort());
    assertEquals(17443, unset.effectiveRedirectHttpsPort());
    ListenConfig set =
        Main.parseConfig("listen:\n  httpsPort: 17443\n  redirectHttpsPort: 443\n").listen();
    assertEquals(443, set.redirectHttpsPort());
    assertEquals(443, set.effectiveRedirectHttpsPort());
    assertThatThrownBy(() -> Main.parseConfig("listen:\n  redirectHttpsPort: -1\n"))
        .rootCause()
        .hasMessage("redirectHttpsPort must be >= 0 and <= 65535, was: -1");
    assertThatThrownBy(() -> Main.parseConfig("listen:\n  redirectHttpsPort: 65536\n"))
        .rootCause()
        .hasMessage("redirectHttpsPort must be >= 0 and <= 65535, was: 65536");
  }

  /// A map entry without value, like `www.example.com:` in the README, is an empty record.
  @Test
  public void emptyMapValueIsEmptyRecord() {
    ProxyConfig cfg = Main.parseConfig("sites:\n  www.example.com:\n");
    assertNotNull(cfg.sites().get("www.example.com"));
    assertNull(cfg.sites().get("www.example.com").upstream());
  }

  @Test
  public void listExpected() {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> Main.parseConfig("listen:\n  hosts:\n    a: b\n"));
    assertThat(ex).hasMessage("Invalid ListenConfig in line 3: hosts must be a sequence");
  }

  @Test
  public void mapExpected() {
    IllegalArgumentException ex =
        assertThrows(IllegalArgumentException.class, () -> Main.parseConfig("sites:\n  - a\n"));
    assertThat(ex).hasMessage("Invalid ProxyConfig in line 2: sites must be a mapping");
  }

  @Test
  public void documentMustBeMapping() {
    IllegalArgumentException ex =
        assertThrows(IllegalArgumentException.class, () -> Main.parseConfig("just text"));
    assertThat(ex).hasMessageContaining("Cannot construct record of type");
  }

  /// The message names the line, not the value, which may be a secret
  @Test
  public void scalarForRecordNamesTheLineNotTheValue() {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class, () -> Main.parseConfig("listen:\n  ssl: top-secret\n"));
    assertThat(assertThrows(IllegalArgumentException.class, () -> Main.parseConfig("")))
        .hasMessageEndingWith("a mapping is expected, found nothing");
    assertThat(ex)
        .hasMessageContaining(
            SslConfig.class.getSimpleName() + ": a mapping is expected, found a scalar in line 2")
        .hasMessageNotContaining("top-secret");
  }

  @Test
  public void environmentWithUnsupportedType() {
    Map<String, String> env = Map.of("XX_RATIO", "0.5");
    RuntimeException ex =
        assertThrows(
            RuntimeException.class,
            () -> EnvInjector.injectFromEnv("XX_", env, EnvErrorsConfig.builder()));
    assertThat(ex).hasStackTraceContaining("Unsupported type double");
  }

  /// A numbered map entry of records needs its `KEY` variable, like a string map
  @Test
  public void environmentMapEntryWithoutKeyIsRejected() {
    Map<String, String> env = Map.of("XX_MAP_0_NUMBER", "234");
    assertThatThrownBy(() -> EnvInjector.injectFromEnv("XX_", env, NestedTestConfig.builder()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Missing env var XX_MAP_0_KEY");
  }

  @Test
  public void environmentMapValueNeedsKey() {
    Map<String, String> env = Map.of("XX_NO_KEYS_0_NUMBER", "1");
    RuntimeException ex =
        assertThrows(
            RuntimeException.class,
            () -> EnvInjector.injectFromEnv("XX_", env, EnvErrorsConfig.builder()));
    assertThat(ex).hasStackTraceContaining("Map value needs to have key");
  }
}
