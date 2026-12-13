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
# render <name> <render-connector.sh args...>: <name> (also the output dir name under $WORK) names the render's
# stderr file, $WORK/err.<name>; a failed render prints it and leaves $WORK/failed.<name> for the checks that need it.
render() {
  local name="$1" err; shift
  err="$WORK/err.$name"
  if ! env -u CDC_DB_HOST -u CDC_DB_PORT -u CDC_DB_NAME -u ANALYTICS_DB_HOST -u KAFKA_BOOTSTRAP \
    -u K8S_NAMESPACE -u CDC_SLOT_FAILOVER "$RENDER" "$@" >/dev/null 2>"$err"; then
    echo "FAIL render $name"; sed 's/^/  | /' "$err"; rc=1; : >"$WORK/failed.$name"
  fi
}
check() { # name, command...
  local name="$1"; shift
  if "$@"; then echo "ok $name"; else echo "FAIL $name"; rc=1; fi
}
# check_after "<render names>" name, command...: runs the check only when none of those renders failed.
check_after() {
  local needs="$1" n; shift
  for n in $needs; do
    if [ -e "$WORK/failed.$n" ]; then echo "skipped: render failed ($1 needs $n)"; return; fi
  done
  check "$@"
}
same_dir() { [ -n "$(ls -A "$1")" ] && diff -r "$1" "$2" >/dev/null; }
same_dir_nonempty() { same_dir "$@"; }

mkdir -p "$WORK/single" "$WORK/tenancy" "$WORK/own" "$WORK/again" "$WORK/strimzi"
render single "$FIX" appointment appointment --out "$WORK/single"
render tenancy "$FIX" appointment appointment --tenancy --out "$WORK/tenancy"
render own "$FIX" appointment appointment --tenancy --database own1 --out "$WORK/own"
render again "$FIX" appointment appointment --tenancy --out "$WORK/again"
render strimzi "$FIX" appointment appointment --tenancy --format strimzi --out "$WORK/strimzi"

check_after "single" renders_golden_single same_dir "$WORK/single" "$GOLD/single"
check_after "tenancy" renders_golden_tenancy same_dir "$WORK/tenancy" "$GOLD/tenancy"
check_after "own" renders_golden_own_db same_dir "$WORK/own" "$GOLD/own-db"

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
check_after "single tenancy own again strimzi" noSecretValueInRenderedConfig no_secret_value

unlisted_absent() { [ -s "$WORK/single/analytics-source-appointment.json" ] && ! grep -rq reason "$WORK/single" "$WORK/tenancy" "$WORK/own" "$WORK/strimzi"; }
check_after "single tenancy own strimzi" unlisted_column_absent unlisted_absent

heartbeat_included() {
  grep -q 'platform\\\\.cdc_heartbeat' "$WORK/single/analytics-source-appointment.json" &&
    grep -q 'cdc.appointment.cdc_heartbeat' "$WORK/single/analytics-sink-appointment.json"
}
check_after "single" heartbeat_always_included heartbeat_included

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
check_after "strimzi" strimzi_format_validates strimzi_valid

# A tenant's own-database source shares the service's topic.prefix, so it needs its own JMX name (custom.metric.tags) and
# its own signal group; the main source has neither tag nor alias in its group (R3-N-44).
own_db_distinct() {
  python3 -I - "$WORK" <<'PY'
import json, sys
w = sys.argv[1]
own = json.load(open(w + "/own/analytics-source-appointment-own1.json"))["config"]
main = json.load(open(w + "/tenancy/analytics-source-appointment.json"))["config"]
ok = (own.get("custom.metric.tags") == "database=own1"
      and own.get("signal.kafka.groupId") == "cdc-signal-appointment-own1"
      and "custom.metric.tags" not in main
      and main.get("signal.kafka.groupId") == "cdc-signal-appointment"
      and own["topic.prefix"] == main["topic.prefix"] == "appointment")
sys.exit(0 if ok else 1)
PY
}
check_after "own tenancy" own_db_source_has_own_metrics_and_signal_group own_db_distinct

check_after "tenancy again" rerender_is_identical same_dir_nonempty "$WORK/tenancy" "$WORK/again"
exit $rc
