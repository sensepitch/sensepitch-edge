# kubeconform schemas

The JSON schemas [kind-deployment-test.sh](../kind-deployment-test.sh) validates the rendered
chart against, one per kind the chart renders, so the validation never downloads anything. Written
by `charts/kind-deployment-test.sh --update-schemas` from the commits pinned in the script; do not
edit them by hand. This directory is outside the chart, `helm package` does not ship it.

| Directory | Source | License |
|---|---|---|
| `v<Kubernetes version>-standalone-strict/` | [yannh/kubernetes-json-schema](https://github.com/yannh/kubernetes-json-schema), converted by its `build.sh` with `openapi2jsonschema` from `api/openapi-spec/swagger.json` of the Kubernetes release | Apache 2.0 |
| `monitoring.coreos.com/` | [datreeio/CRDs-catalog](https://github.com/datreeio/CRDs-catalog), the ServiceMonitor CRD as contributed by pull request with its CRD Extractor; the Prometheus Operator version is not recorded | MIT |

`standalone-strict` is the variant `kubeconform -strict` uses: every `$ref` is inlined and
unknown fields are rejected, hence the size of `deployment-apps-v1.json` (689 KB).
