#!/usr/bin/env bash
# Checks render-connector.sh against the hand-written golden files. Prints "ok <name>" or "FAIL <name>".
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
RENDER="$HERE/../render-connector.sh"
FIX="$HERE/golden/allowlist.yaml"
GOLD="$HERE/golden"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
rc=0

# Same environment for every render: no inherited CDC_*/ANALYTICS_* values.
# Each render keeps its stderr in its own file, $WORK/err.<out dir name>; a failed render prints it.
render() { # args end with: --out <dir>
  local out="${*: -1}" err
  err="$WORK/err.$(basename "$out")"
  if ! env -u CDC_DB_HOST -u CDC_DB_PORT -u CDC_DB_NAME -u ANALYTICS_DB_HOST -u KAFKA_BOOTSTRAP \
    -u K8S_NAMESPACE -u CDC_SLOT_FAILOVER "$RENDER" "$@" >/dev/null 2>"$err"; then
    echo "FAIL render $(basename "$out")"; sed 's/^/  | /' "$err"; rc=1
  fi
}
check() { # name, command...
  local name="$1"; shift
  if "$@"; then echo "ok $name"; else echo "FAIL $name"; rc=1; fi
}
same_dir() { [ -n "$(ls -A "$1")" ] && diff -r "$1" "$2" >/dev/null; }
same_dir_nonempty() { same_dir "$@"; }

mkdir -p "$WORK/single" "$WORK/tenancy" "$WORK/own" "$WORK/again" "$WORK/strimzi"
render "$FIX" appointment appointment --out "$WORK/single"
render "$FIX" appointment appointment --tenancy --out "$WORK/tenancy"
render "$FIX" appointment appointment --tenancy --database own1 --out "$WORK/own"
render "$FIX" appointment appointment --tenancy --out "$WORK/again"
render "$FIX" appointment appointment --tenancy --format strimzi --out "$WORK/strimzi"

check renders_golden_single same_dir "$WORK/single" "$GOLD/single"
check renders_golden_tenancy same_dir "$WORK/tenancy" "$GOLD/tenancy"
check renders_golden_own_db same_dir "$WORK/own" "$GOLD/own-db"

no_secret_value() {
  python3 -I - "$WORK" <<'PY'
import json, pathlib, sys, yaml
seen = 0
for p in pathlib.Path(sys.argv[1]).rglob("*"):
    if p.suffix == ".json":
        cfg = json.loads(p.read_text())["config"]
    elif p.suffix == ".yaml":
        cfg = yaml.safe_load(p.read_text())["spec"]["config"]
    else:
        continue
    seen += 1
    for k, v in cfg.items():
        if k.endswith(("password", "hmac.key")) and not str(v).startswith(("${file:", "${secrets:")):
            sys.exit(1)
sys.exit(0 if seen else 1)
PY
}
check noSecretValueInRenderedConfig no_secret_value

unlisted_absent() { [ -s "$WORK/single/analytics-source-appointment.json" ] && ! grep -rq reason "$WORK/single" "$WORK/tenancy" "$WORK/own" "$WORK/strimzi"; }
check unlisted_column_absent unlisted_absent

heartbeat_included() {
  grep -q 'platform\\\\.cdc_heartbeat' "$WORK/single/analytics-source-appointment.json" &&
    grep -q 'cdc.appointment.cdc_heartbeat' "$WORK/single/analytics-sink-appointment.json"
}
check heartbeat_always_included heartbeat_included

strimzi_valid() {
  python3 -I - "$WORK/strimzi" <<'PY'
import pathlib, sys, yaml
files = sorted(pathlib.Path(sys.argv[1]).glob("*.yaml"))
if len(files) != 2:
    sys.exit(1)
for p in files:
    d = yaml.safe_load(p.read_text())
    if d["kind"] != "KafkaConnector" or not d["spec"].get("class"):
        sys.exit(1)
    if d["metadata"]["labels"]["strimzi.io/cluster"] != "elioo-connect":
        sys.exit(1)
    if d["metadata"]["name"].startswith("analytics-source-"):
        c = d["spec"]["config"]
        want = {
            "signal.consumer.security.protocol": "SASL_SSL",
            "signal.consumer.sasl.mechanism": "SCRAM-SHA-512",
            "signal.consumer.sasl.jaas.config": "${secrets:kafka/kafka-connect:sasl.jaas.config}",
            "signal.consumer.ssl.truststore.type": "PEM",
            "signal.consumer.ssl.truststore.certificates": "${secrets:kafka/elioo-kafka-cluster-ca-cert:ca.crt}",
            "signal.kafka.bootstrap.servers": "elioo-kafka-kafka-bootstrap:9093",
        }
        if any(c.get(k) != v for k, v in want.items()):
            sys.exit(1)
sys.exit(0)
PY
}
check strimzi_format_validates strimzi_valid

check rerender_is_identical same_dir_nonempty "$WORK/tenancy" "$WORK/again"
exit $rc
