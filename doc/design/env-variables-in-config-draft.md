# Environment variables in the configuration file (draft)

How a value of the YAML configuration file can come from an environment variable. Concerns the
loading in [`Main`](../../src/main/java/org/sensepitch/edge/Main.java) (`loadConfig`,
`parseConfig`) and [`RecordConstructor`](../../src/main/java/org/sensepitch/edge/config/RecordConstructor.java),
which builds the configuration records from the composed YAML node tree. Nothing of it is built.
Written on 2026-12-02 from the maintainer's requirements; everything beyond the requirements is
the agent's proposal for review.

## Purpose and scope

Today the edge reads its configuration either from a file (the first argument) or from the
`SENSEPITCH_EDGE_*` variables ([`EnvInjector`](../../src/main/java/org/sensepitch/edge/EnvInjector.java)),
never both. A secret ([`SecretConfig`](../../src/main/java/org/sensepitch/edge/SecretConfig.java))
is inline or a file. So a value that differs per deployment, or a secret that the platform hands
over as an environment variable, cannot be combined with a configuration file.

Requirements of the maintainer, 2026-12-02:

1. A secret can come from an environment variable, e.g. the IPinfo token
   (`ipLookup.ipInfo.token`).
2. A URL component or a whole endpoint can come from an environment variable, e.g. the host of a
   request log destination.
3. The configuration file keeps reasonable defaults, so a variable is only needed where a
   deployment differs.

Bounds from `AGENTS.md`: network and configuration input is validated where it enters, an error
names the setting and the line, never a value (it may be a secret); the configuration from the
`SENSEPITCH_EDGE_*` variables alone keeps working.

## Overview

A placeholder in a value of the file is replaced by the variable when the file is loaded, at the
start and on every reload. Example of the proposed form:

```yaml
ipLookup:
  ipInfo:
    token:
      value: ${IPINFO_TOKEN}
requestLog:
  destinations:
    - type: otlp
      otlp:
        endpoint: http://${LOG_HOST:-victorialogs}:9428/insert/opentelemetry/v1/logs
```

Requirement 1 is the first value, 2 and 3 the second: a component of a URL, with the default in
the file.

## Design decisions

All proposals of the agent, 2026-12-02, for review.

### Shell form: `${NAME}`, `${NAME:-default}`, `${NAME:?message}`, `$$`

The form most products with YAML configuration share, see "Implementations investigated":
Docker Compose, Vector, Grafana Loki, and with an `env:` prefix the OpenTelemetry Collector. It
is the form operators know from the shell and Compose files. `NAME` is letters, digits and `_`.

- `${NAME}`: the variable; unset is an error, see below.
- `${NAME:-default}`: the default if the variable is unset or empty, requirement 3. The default
  may contain any character except `}`, so a host, a port or a path fits.
- `${NAME:?message}`: unset or empty is an error with the operator's message.
- `$$`: a literal `$`, so a value can contain `${` when it must. A `$` not followed by `{` or `$`
  stays as it is, so existing values with a `$`, e.g. a password, are unaffected.

The forms without a colon (`${NAME-default}`: only unset, not empty) are left out: one rule for
"unset or empty" is enough and avoids a value that is set but empty slipping through.

### Inside a value, not only a whole value

Requirement 2 needs a placeholder inside a longer value (`http://${LOG_HOST}:9428/...`). This
rules out SnakeYAML's built-in, which replaces a whole value only, see below. Several
placeholders in one value are allowed.

### An unset variable without default rejects the configuration

The start fails, a reload is rejected and the active configuration stays, with
`Environment variable NAME is not set, in line N`; never the value. Compose, Loki, Filebeat and
Prometheus put an empty string instead: an empty IPinfo token or host would fail later and less
clearly, or not at all (an empty optional value). A default (`${NAME:-}` for an explicit empty
default) states the intent.

### On the parsed values, before the records are built

The placeholders are replaced in the scalar values of the composed node tree, between
`Yaml.compose` and `RecordConstructor.construct`, keeping the node positions for the line in
error messages. Not on the raw text before parsing (as Loki and Filebeat do): a variable's value
could then break or change the YAML structure (a `:` or a line break in a secret), which is an
injection of structure from outside the file. Keys are not replaced (as Compose and Vector): a key
names a setting or, in a map, a domain key such as a site host, and is validated as such; no
requirement needs it.

The text is converted afterwards by the type of the record component, like any value
(`RecordConstructor.createValueObject`), so `timeoutMillis: ${TIMEOUT:-5000}` becomes a `long`
and an invalid result is refused like a typed value, naming the setting and the line. No type
guessing as in APISIX.

### Always on, no switch

Vector requires `--dangerously-allow-env-var-interpolation` and Loki `-config.expand-env`. Their
concern is a value that contains `${` by accident. Here only `${` and `$$` are special, an
unexpected placeholder fails loudly instead of being replaced silently (unset is an error), and
the README states the escape. A switch would make requirement 1 depend on a second setting.

### Secrets: masked where the field is a secret

A placeholder in a `SecretConfig` value is masked in the configuration dump (`Proxy.toYaml`) like
any inline secret. A placeholder in another field is dumped with its value, as any value of that
field; the README tells to put secrets into secret fields. The variables of the process cannot
change while it runs, so a reload substitutes the same values and no watching is needed.

### The variables come from the caller

`Main.Application.create` already gets the environment as a map (`System.getenv()` in `main`, a
map in tests); the loading and the reload lambda pass it on. Tests use their own map, no test
reads the real environment.

## Implementations investigated

Read on 2026-12-02 from the documentation pages, unless noted.

| Product | Placeholder | Default | Unset, no default | Escape | On by default |
|---|---|---|---|---|---|
| Docker Compose | `${VAR}`, `$VAR` | `${VAR:-d}`, `${VAR-d}` | empty, warning; `${VAR:?msg}` fails | `$$` | yes |
| OpenTelemetry Collector | `${env:VAR}` | `${env:VAR:-d}` | not documented | `$$` | yes |
| Vector | `${VAR}`, `$VAR` | `${VAR:-d}`, `${VAR-d}` | `${VAR:?msg}` fails | `$$` | no |
| Grafana Loki | `${VAR}` | `${VAR:-d}` | empty | not documented | no |
| Filebeat | `${VAR}` | `${VAR:d}` | empty; `${VAR:?msg}` fails | `$${` | yes |
| Prometheus | `${var}`, `$var`, only in `external_labels` | – | empty | `$$` | yes |
| Spring Boot | `${name}` | `${name:d}` | not documented | not documented | yes |
| Apache APISIX | `${{VAR}}` | `${{VAR:=d}}` | error | none | yes |

- **Docker Compose**
  ([interpolation](https://docs.docker.com/reference/compose-file/interpolation/)): "applies only
  to YAML values, not to keys"; unset without default becomes empty with a warning. The model for
  the shell form and `$$`.
- **OpenTelemetry Collector**
  ([configuration](https://opentelemetry.io/docs/collector/configuration/#environment-variables)):
  `${env:DB_KEY:-some-default-var}`, "using the bash syntax"; the `env:` prefix because other
  providers exist (`${file:...}`), which the edge does not need.
- **Vector** ([environment variables](https://vector.dev/docs/reference/environment_variables/)),
  an observability data pipeline for logs and metrics (Rust, Datadog): "substitutes environment
  variables in string values after parsing the configuration", not in keys; "disabled by default
  (since v0.57.0)", enabled with `--dangerously-allow-env-var-interpolation`. Why it was made
  opt-in is not stated on the page.
- **Grafana Loki** ([configure](https://grafana.com/docs/loki/latest/configure/)): needs
  `-config.expand-env`; the substitution "occurs before the YAML file is parsed", on the text.
- **Filebeat**
  ([environment variables](https://www.elastic.co/guide/en/beats/filebeat/current/using-environ-vars.html)):
  `${VAR:default_value}` with a plain colon, `${VAR:?error_text}`; "occurs before the YAML file is
  parsed".
- **Prometheus**
  ([configuration](https://prometheus.io/docs/prometheus/latest/configuration/configuration/)):
  expansion is documented only for `external_labels`; unset becomes empty.
- **Spring Boot**
  ([external configuration](https://docs.spring.io/spring-boot/reference/features/external-config.html)):
  `${name}`, default `${name:Unknown}`; read from a summary of the page, not verbatim, lower
  confidence.
- **Apache APISIX**, `conf/config.yaml`, from the source
  ([`apisix/cli/file.lua`](https://raw.githubusercontent.com/apache/apisix/master/apisix/cli/file.lua),
  master): `${{VAR}}` and `${{VAR:=default}}`, "we use '${{var}}' because '$var' and '${var}' are
  taken by Nginx"; on the parsed values, keys included; unset without default fails with "can't
  find environment variable VAR"; a substituted value that looks like a number or boolean is
  converted; no escape. Not documented on its documentation pages that were read. The edge has no
  nginx, so its reason for the double braces does not apply.
- **SnakeYAML 2.7**, the parser in use, has `org.yaml.snakeyaml.env.EnvScalarConstructor` (read
  from the jar, 2026-12-02): pattern
  `^\$\{\s*(?<name>\w+)((?<separator>:?(-|\?))(?<value>\S+)?)?\s*\}$`, so `${VAR}`,
  `${VAR:-d}`, `${VAR-d}`, `${VAR:?msg}`, `${VAR?msg}`, but only as the whole value and with a
  default without spaces; an unset plain `${VAR}` becomes empty; it is a `Constructor` activated
  by the `!ENV` tag, while the edge composes the node tree and builds the records itself. Its
  whole-value restriction fails requirement 2.

## Alternatives considered

- **A third form of secret, `{env: NAME}`:** meets requirement 1 for secrets only, not 2 and 3.
- **The `SENSEPITCH_EDGE_*` variables over the file:** a variable overrides a key of the file.
  Meets 1 and 3, a whole endpoint of 2 but not a component; needs precedence rules for maps and
  lists and for a reload of the file with fixed variables; more code than placeholders.
- **SnakeYAML's `EnvScalarConstructor`:** least code, but whole values only, see above.
- **APISIX's `${{VAR}}`:** meets all requirements, but a form few operators know, chosen for a
  reason (nginx) that does not apply.
- **Substitution on the raw text:** lets a variable change the YAML structure, see "On the parsed
  values".

## Limitations

- A substituted value of a field that is not a secret appears in the configuration dump and the
  log.
- A variable changed for a running process is not seen; the process environment is fixed. A
  restart reads it.
- The configuration from `SENSEPITCH_EDGE_*` variables alone has no placeholders; it has the
  values directly.

