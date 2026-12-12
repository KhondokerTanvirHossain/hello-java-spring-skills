#!/usr/bin/env bash
# Renders the production and one-node kustomizations and validates them against the Strimzi CRDs.
# Each missing tool prints "skipped: <tool> not installed" and the script still exits 0.
set -euo pipefail
cd "$(dirname "$0")"

STRIMZI_VERSION=1.3.1
if ! command -v kubectl > /dev/null 2>&1; then
  echo "skipped: kubectl not installed"
  exit 0
fi
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
kubectl kustomize strimzi > "$out/production.yaml"
kubectl kustomize --load-restrictor=LoadRestrictionsNone strimzi/one-node > "$out/one-node.yaml"
echo "rendered: strimzi ($(grep -c '^kind:' "$out/production.yaml") objects, $(grep -c '^kind: KafkaConnect$' "$out/production.yaml") KafkaConnect), strimzi/one-node ($(grep -c '^kind:' "$out/one-node.yaml") objects, $(grep -c '^kind: KafkaConnect$' "$out/one-node.yaml") KafkaConnect)"

if ! command -v kubeconform > /dev/null 2>&1; then
  echo "skipped: kubeconform not installed"
  exit 0
fi
# The Strimzi CRDs are fetched as JSON schemas from the release tag, not from memory.
crds=$(mktemp -d)
trap 'rm -rf "$out" "$crds"' EXIT
for crd in 040-Crd-kafka 043-Crd-kafkatopic 044-Crd-kafkauser 045-Crd-kafkanodepool 041-Crd-kafkaconnect 047-Crd-kafkaconnector; do
  curl -fsSL "https://raw.githubusercontent.com/strimzi/strimzi-kafka-operator/$STRIMZI_VERSION/install/cluster-operator/$crd.yaml" -o "$crds/$crd.yaml"
done
if command -v python3 > /dev/null 2>&1 && python3 -I -c 'import yaml' 2> /dev/null; then
  for f in "$crds"/*.yaml; do
    python3 -I - "$f" "$crds" <<'PY'
import json, os, sys, yaml
crd = yaml.safe_load(open(sys.argv[1]))
group, kind = crd["spec"]["group"], crd["spec"]["names"]["kind"]
os.makedirs(os.path.join(sys.argv[2], group), exist_ok=True)
for v in crd["spec"]["versions"]:
    json.dump(v["schema"]["openAPIV3Schema"], open(os.path.join(sys.argv[2], group, f"{kind.lower()}_{v['name']}.json"), "w"))
PY
  done
  for f in "$out/production.yaml" "$out/one-node.yaml"; do
    kubeconform -strict -schema-location default \
      -schema-location "$crds/{{.Group}}/{{.ResourceKind}}_{{.ResourceAPIVersion}}.json" \
      -summary "$f"
  done
else
  echo "skipped: python3 with PyYAML (needed to convert the Strimzi CRDs) not installed"
fi
