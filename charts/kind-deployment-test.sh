#!/usr/bin/env bash
# Deployment test of the standalone chart (charts/sensepitch-edge), TODO.md item 3.
#
# 1. Offline checks: `helm lint --strict`, `helm template` rendered and validated by kubeconform
#    against the JSON schemas in charts/kubeconform-schemas, never downloaded, and the render
#    refused with a too short terminationGracePeriodSeconds.
# 2. On a disposable single-node kind cluster, pinned kind and node image: builds the edge image
#    once from the JAR in target/, loads it with `kind load image-archive`, installs the chart with
#    `helm upgrade --install --wait` and `image.pullPolicy=Never`, then verifies
#    - pod readiness and HTTPS through the Service, from a client pod inside the cluster,
#    - a rotated TLS Secret reaches the running pods: each logs the certificate reload and the
#      Service serves the new certificate, without a pod restart,
#    - a deleted pod completes its graceful shutdown (log line "Shutdown complete") before the
#      kubelet's SIGKILL at the end of terminationGracePeriodSeconds,
#    - HTTP redirect, HTTPS body and client address through the DaemonSet's node ports.
#
# Packages the JAR the build verified, it never builds one: run `./mvnw verify` (or
# `./mvnw package` while iterating) first, see doc/design/oci-image.md.
#
# Needs: docker, kind (version below), kubectl, helm, kubeconform, openssl. The deployment pulls
# the pinned node and client images unless Docker has them already. The cluster is deleted on
# exit, also on failure; a failure first prints the pods, events and edge logs.
#
# Usage: charts/kind-deployment-test.sh                    (from any directory)
#        charts/kind-deployment-test.sh --update-schemas   downloads the schemas listed below
#          from the pinned commits into charts/kubeconform-schemas and exits; needs curl. To move
#          to newer schemas, change the commits or KUBERNETES_VERSION (with the node image), run
#          it and review the diff. A kind the chart starts to render is added to the lists.
set -euo pipefail

readonly KIND_VERSION=v0.33.0
# The default node image of kind v0.33.0, from its release notes
readonly NODE_IMAGE=kindest/node:v1.37.0@sha256:a1ed56cfb0e7b93589bdf97c8cd566405a265939e3620fc4f5de89adff580ae5
readonly KUBERNETES_VERSION=1.37.0
# Kubernetes schemas, Apache 2.0; the standalone-strict variant is the one kubeconform -strict uses
readonly KUBERNETES_SCHEMA_SOURCE=https://raw.githubusercontent.com/yannh/kubernetes-json-schema/8f3a9bddccbbf525cf0ec3580f752659011e1fa8
readonly KUBERNETES_SCHEMA_SUBDIR=v$KUBERNETES_VERSION-standalone-strict
readonly KUBERNETES_SCHEMAS=(
  configmap-v1 daemonset-apps-v1 deployment-apps-v1 poddisruptionbudget-policy-v1 service-v1)
# Schemas of custom resources, MIT
readonly CRD_SCHEMA_SOURCE=https://raw.githubusercontent.com/datreeio/CRDs-catalog/b50f3fbc45169a14b6d2d3f767b32fd96ef4a3fa
readonly CRD_SCHEMAS=(monitoring.coreos.com/servicemonitor_v1)
# The in-cluster HTTPS client; the edge image has no curl
readonly CLIENT_IMAGE_SOURCE=curlimages/curl:8.17.0@sha256:935d9100e9ba842cdb060de42472c7ca90cfe9a7c96e4dacb55e79e560b3ff40
# The local name it is loaded under: the node cannot resolve a reference with a digest to an image
# `kind load` imported, so the pod would fail with ErrImageNeverPull
readonly CLIENT_IMAGE=sensepitch-edge-test-client:curl-8.17.0

readonly CLUSTER=sensepitch-edge-chart-test
readonly NAMESPACE=sensepitch-edge
readonly RELEASE=edge
readonly EDGE_IMAGE=sensepitch-edge:kind-test
readonly TLS_SECRET=sensepitch-edge-tls
# Selector labels of the chart, see _helpers.tpl
readonly POD_SELECTOR=app.kubernetes.io/name=sensepitch-edge,app.kubernetes.io/instance=$RELEASE
readonly CONTAINER=edge
# The text of the localhost site the chart adds when values.config has no sites
readonly DEFAULT_SITE_TEXT="Sensepitch Edge is running. Configure sites in values.config."

# Bounds, each for one event of several steps on a possibly slow or loaded machine
readonly CLUSTER_START_TIMEOUT=180s
readonly ROLLOUT_TIMEOUT=300s
# The kubelet updates a mounted Secret on its periodic pod sync (syncFrequency, 1 minute by
# default) plus the propagation delay of its cache; inferred from the kubelet documentation
readonly SECRET_ROTATION_TIMEOUT=180
readonly REQUEST_TIMEOUT_SECONDS=10
# Requests through the Service after the rotation; with two pods, the chance that all of them hit
# the same pod is 2^-9
readonly ROTATED_REQUESTS=10

script_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
project_dir=$(dirname "$script_dir")
chart_dir=$script_dir/sensepitch-edge
schema_dir=$script_dir/kubeconform-schemas
work_dir=$(mktemp -d "${TMPDIR:-/tmp}/sensepitch-kind-test.XXXXXX")
cluster_created=

log() { printf '\n== %s\n' "$*"; }
die() { printf 'FAILED: %s\n' "$*" >&2; exit 1; }

cleanup() {
  local result=$?
  if [ -n "$cluster_created" ]; then
    if [ "$result" -ne 0 ]; then
      kubectl --namespace "$NAMESPACE" get pods -o wide >&2 || true
      kubectl --namespace "$NAMESPACE" get events --sort-by=.lastTimestamp >&2 || true
      kubectl --namespace "$NAMESPACE" logs --selector "$POD_SELECTOR" --container "$CONTAINER" \
        --tail=20 --prefix >&2 || true
    fi
    kind delete cluster --name "$CLUSTER" >/dev/null 2>&1 || true
  fi
  # wait for background log streams before removing their files
  wait || true
  rm -rf "$work_dir"
  exit "$result"
}
trap cleanup EXIT

# Downloads all schemas into the work directory first, so a failed download changes none
update_schemas() {
  command -v curl >/dev/null || die "curl is not on PATH"
  local name staged=$work_dir/schemas
  for name in "${KUBERNETES_SCHEMAS[@]}"; do
    curl --silent --show-error --fail --create-dirs \
      --output "$staged/$KUBERNETES_SCHEMA_SUBDIR/$name.json" \
      "$KUBERNETES_SCHEMA_SOURCE/$KUBERNETES_SCHEMA_SUBDIR/$name.json"
  done
  for name in "${CRD_SCHEMAS[@]}"; do
    curl --silent --show-error --fail --create-dirs --output "$staged/$name.json" \
      "$CRD_SCHEMA_SOURCE/$name.json"
  done
  # keeps the README, replaces the schema files, drops the ones no longer listed
  find "$schema_dir" -name '*.json' -delete 2>/dev/null || true
  mkdir -p "$schema_dir"
  cp -R "$staged/." "$schema_dir/"
  find "$schema_dir" -type d -empty -delete
  git -C "$schema_dir" status --short -- . || true
}

case "${1-}" in
  "") ;;
  --update-schemas) update_schemas; exit 0 ;;
  *) die "usage: $0 [--update-schemas]" ;;
esac

for tool in docker kind kubectl helm kubeconform openssl; do
  command -v "$tool" >/dev/null || die "$tool is not on PATH"
done
kind version | grep -qF "kind $KIND_VERSION " \
  || die "kind $KIND_VERSION required, found: $(kind version)"
shopt -s nullglob
jars=("$project_dir"/target/sensepitch-edge-*-with-dependencies.jar)
shopt -u nullglob
[ "${#jars[@]}" -eq 1 ] \
  || die "expected one shaded JAR in target/, found ${#jars[@]}; run ./mvnw clean verify"

# --- offline checks

log "helm lint and kubeconform"
helm lint "$chart_dir" --strict
node_ingress_args=(--set nodeIngress.enabled=true --set-string nodeSelector.ingress=true)
for variant in "" "--set serviceMonitor.enabled=true" "${node_ingress_args[*]}"; do
  # shellcheck disable=SC2086 # the variant is a list of arguments
  helm template "$RELEASE" "$chart_dir" --namespace "$NAMESPACE" $variant \
    >"$work_dir/rendered.yaml"
  # only local schema locations: no download, and a kind without a schema is an error
  if ! kubeconform -strict -summary \
      -schema-location "$schema_dir/$KUBERNETES_SCHEMA_SUBDIR/{{ .ResourceKind }}{{ .KindSuffix }}.json" \
      -schema-location "$schema_dir/{{ .Group }}/{{ .ResourceKind }}_{{ .ResourceAPIVersion }}.json" \
      "$work_dir/rendered.yaml" >"$work_dir/kubeconform.txt"; then
    cat "$work_dir/kubeconform.txt"
    if grep -qF "could not find schema" "$work_dir/kubeconform.txt"; then
      die "schema missing: add it to the schema lists of this script, run $0 --update-schemas"
    fi
    die "the rendered chart does not match the schemas"
  fi
  cat "$work_dir/kubeconform.txt"
done
if helm template "$RELEASE" "$chart_dir" --set terminationGracePeriodSeconds=10 \
    >/dev/null 2>"$work_dir/refused.txt"; then
  die "the render accepted a grace period shorter than the shutdown timeout"
fi
grep -F "must exceed config.process.shutdown.timeoutMillis" "$work_dir/refused.txt"

if helm template "$RELEASE" "$chart_dir" --set nodeIngress.enabled=true \
    >/dev/null 2>"$work_dir/refused.txt"; then
  die "the render accepted node ingress without a node selector"
fi
grep -F "requires a nonempty nodeSelector" "$work_dir/refused.txt"

# --- images and cluster

log "build $EDGE_IMAGE from ${jars[0]#"$project_dir"/}"
docker build --quiet --tag "$EDGE_IMAGE" "$project_dir"
docker pull --quiet "$CLIENT_IMAGE_SOURCE"
docker tag "$CLIENT_IMAGE_SOURCE" "$CLIENT_IMAGE"

log "create kind cluster $CLUSTER"
kind delete cluster --name "$CLUSTER" >/dev/null 2>&1 || true
cluster_created=yes
kind create cluster --name "$CLUSTER" --image "$NODE_IMAGE" --wait "$CLUSTER_START_TIMEOUT" \
  --kubeconfig "$work_dir/kubeconfig"
export KUBECONFIG=$work_dir/kubeconfig
# Only the platform of the Docker host: kind imports with `ctr images import --all-platforms`, which
# fails with "content digest ... not found" on an image of Docker's containerd image store (the
# default of the GitHub runners) that has the content of its local platform only, like the
# multi-platform client image; `kind load docker-image` exports all platforms. kind issues 4050
# (open) and 4224; kind main still imports so (pkg/cluster/nodeutils/util.go, 2026-12-01).
platform=$(docker version --format '{{.Server.Os}}/{{.Server.Arch}}')
docker save --platform "$platform" --output "$work_dir/images.tar" "$EDGE_IMAGE" "$CLIENT_IMAGE"
kind load image-archive --name "$CLUSTER" "$work_dir/images.tar"

# --- TLS Secret and install

# A self-signed certificate per generation, its common name tells which one the edge serves
make_certificate() {
  openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 1 \
    -subj "/CN=$1" -addext subjectAltName=DNS:localhost \
    -keyout "$work_dir/$1.key" -out "$work_dir/$1.crt" 2>/dev/null
}

# Creates or replaces the TLS Secret with the given certificate generation
apply_tls_secret() {
  kubectl --namespace "$NAMESPACE" create secret tls "$TLS_SECRET" \
    --cert "$work_dir/$1.crt" --key "$work_dir/$1.key" --dry-run=client --output yaml \
    | kubectl apply --filename -
}

make_certificate edge-first
make_certificate edge-rotated
kubectl create namespace "$NAMESPACE"
apply_tls_secret edge-first

log "helm upgrade --install"
helm upgrade --install "$RELEASE" "$chart_dir" --namespace "$NAMESPACE" \
  --set image.repository="${EDGE_IMAGE%:*}" --set image.tag="${EDGE_IMAGE#*:}" \
  --set image.pullPolicy=Never --wait --timeout "$ROLLOUT_TIMEOUT"

# --- readiness and HTTPS through the Service

log "readiness"
kubectl --namespace "$NAMESPACE" wait pod --selector "$POD_SELECTOR" --for condition=Ready \
  --timeout "$ROLLOUT_TIMEOUT"
mapfile -t pods < <(kubectl --namespace "$NAMESPACE" get pods --selector "$POD_SELECTOR" \
  --output jsonpath='{range .items[*]}{.metadata.name}{"\n"}{end}')
[ "${#pods[@]}" -ge 2 ] || die "expected the default two replicas, found ${#pods[@]}"
printf 'ready: %s\n' "${pods[*]}"
restarts_before=$(kubectl --namespace "$NAMESPACE" get pods --selector "$POD_SELECTOR" \
  --output jsonpath='{.items[*].status.containerStatuses[0].restartCount}')

service_ip=$(kubectl --namespace "$NAMESPACE" get service "$RELEASE-sensepitch-edge" \
  --output jsonpath='{.spec.clusterIP}')
kubectl --namespace "$NAMESPACE" run client --image "$CLIENT_IMAGE" --image-pull-policy Never \
  --restart Never --command -- sleep infinity
kubectl --namespace "$NAMESPACE" wait pod client --for condition=Ready --timeout "$ROLLOUT_TIMEOUT"

# One HTTPS request through the Service's cluster IP, prints the body, then the subject of the
# served certificate
https_request() {
  kubectl --namespace "$NAMESPACE" exec client -- curl --silent --show-error --fail --insecure \
    --max-time "$REQUEST_TIMEOUT_SECONDS" --resolve "localhost:443:$service_ip" \
    --write-out '\n%{certs}' https://localhost/ | sed -n '1p; s/^Subject: *//p'
}

log "HTTPS through the Service $service_ip"
response=$(https_request)
printf '%s\n' "$response"
[ "$(sed -n 1p <<<"$response")" = "$DEFAULT_SITE_TEXT" ] || die "unexpected body"
grep -qE "CN ?= ?edge-first\$" <<<"$response" || die "not the first certificate"

# --- Secret rotation

# Waits until the log of a pod has a line with the text, at most the given seconds. Reacts on the
# line, no polling; the log stream is stopped afterwards, in a pipe `grep --max-count` alone would
# leave it waiting for the next line.
await_log_line() {
  local pod=$1 text=$2 seconds=$3 stream result=0
  exec {stream}< <(kubectl --namespace "$NAMESPACE" logs --follow "$pod" --container "$CONTAINER")
  local stream_pid=$!
  timeout "$seconds" grep --max-count 1 -F "$text" <&"$stream" || result=$?
  kill "$stream_pid" 2>/dev/null || true
  exec {stream}<&-
  return "$result"
}

log "rotate the TLS Secret"
apply_tls_secret edge-rotated
rotated=$(date +%s)
for pod in "${pods[@]}"; do
  await_log_line "$pod" "Certificates reloaded" "$SECRET_ROTATION_TIMEOUT" \
    || die "$pod did not reload the certificate within $SECRET_ROTATION_TIMEOUT s"
  printf '%s reloaded %d s after the rotation\n' "$pod" "$(($(date +%s) - rotated))"
done
for _ in $(seq "$ROTATED_REQUESTS"); do
  response=$(https_request)
  grep -qE "CN ?= ?edge-rotated\$" <<<"$response" \
    || die "old certificate after the rotation: $response"
done
printf 'all %d requests served the rotated certificate\n' "$ROTATED_REQUESTS"
restarts_after=$(kubectl --namespace "$NAMESPACE" get pods --selector "$POD_SELECTOR" \
  --output jsonpath='{.items[*].status.containerStatuses[0].restartCount}')
[ "$restarts_before" = "$restarts_after" ] \
  || die "restart counts changed from $restarts_before to $restarts_after"

# --- graceful shutdown

log "terminate ${pods[0]}"
grace=$(kubectl --namespace "$NAMESPACE" get pod "${pods[0]}" \
  --output jsonpath='{.spec.terminationGracePeriodSeconds}')
kubectl --namespace "$NAMESPACE" logs --follow "${pods[0]}" --container "$CONTAINER" \
  >"$work_dir/terminated.log" 2>&1 &
log_stream=$!
start=$(date +%s)
# The kubelet sends SIGKILL after the grace period; the deletion then finishes too, so the
# bound only guards against a hanging API server
kubectl --namespace "$NAMESPACE" delete pod "${pods[0]}" --wait --timeout "$ROLLOUT_TIMEOUT"
end=$(date +%s)
# the stream ends with the container
wait "$log_stream" || true
grep -F "Shutdown started" "$work_dir/terminated.log"
# Logged as the last step of the shutdown hook; a SIGKILL at the end of the grace period
# would have prevented it
grep -F "Shutdown complete" "$work_dir/terminated.log" \
  || die "no completed shutdown in the log of ${pods[0]}"
printf 'pod deleted after %d s, terminationGracePeriodSeconds %d\n' "$((end - start))" "$grace"

# --- direct node ingress from outside the cluster

log "direct HTTP and HTTPS on a labelled node"
node=$CLUSTER-control-plane
kubectl label node "$node" ingress=true
helm upgrade "$RELEASE" "$chart_dir" --namespace "$NAMESPACE" --reuse-values \
  "${node_ingress_args[@]}" --wait --timeout "$ROLLOUT_TIMEOUT"
workload=$RELEASE-sensepitch-edge
kubectl --namespace "$NAMESPACE" rollout status "daemonset/$workload" --timeout "$ROLLOUT_TIMEOUT"
node_ip=$(kubectl get node "$node" --output jsonpath='{.status.addresses[?(@.type=="InternalIP")].address}')
# A separate container on kind's bridge connects directly to the node's host ports.
# curl reports its own socket address independently of the edge's request log.
direct_curl=(docker run --rm -i --network kind --entrypoint curl "$CLIENT_IMAGE" --silent --show-error --noproxy '*'
  --max-time "$REQUEST_TIMEOUT_SECONDS")
path=/node-ingress-test
redirect=$("${direct_curl[@]}" --resolve "localhost:80:$node_ip" --output /dev/null \
  --write-out '%{http_code} %header{location}' "http://localhost$path?probe=1")
[ "$redirect" = "308 https://localhost$path?probe=1" ] || die "unexpected redirect: $redirect"
response=$("${direct_curl[@]}" --resolve "localhost:443:$node_ip" --cacert /dev/stdin \
  --write-out '\n%{http_code} %{local_ip}' "https://localhost$path?probe=1" <"$work_dir/edge-rotated.crt")
[ "${response%$'\n'*}" = "$DEFAULT_SITE_TEXT" ] || die "unexpected HTTPS body: $response"
read -r status client_ip <<<"${response##*$'\n'}"
[ "$status" = 200 ] && [ -n "$client_ip" ] || die "unexpected HTTPS result: $response"
pod=$(kubectl --namespace "$NAMESPACE" get pods --selector "$POD_SELECTOR" \
  --output jsonpath='{.items[?(@.metadata.ownerReferences[0].kind=="DaemonSet")].metadata.name}')
record=$(await_log_line "$pod" "\"url.path\":\"$path\"" "$REQUEST_TIMEOUT_SECONDS") \
  || die "no request log for $path"
grep -F "\"client.address\":\"$client_ip\"" <<<"$record" || die "unexpected peer: $record"

log "PASSED"
