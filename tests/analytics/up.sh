#!/usr/bin/env bash
# The analytics smoke (P52, GUIDE §19; scripts/build-sample.sh --demo-analytics): a demo's whole pipeline, end to end through
# the gateway. A booking in appointment's database reaches the report of the analytics service through Debezium, Kafka, the
# JDBC sink and the report refresh, within 150 s; the patient's id is hashed on the way, a column the allowlist does not name
# never arrives, a cancel leaves the report, the heartbeat is fresh, a patient cannot read the report, and the analytics
# admin can. With --tenancy (the demo's docker-compose.tenancy.yml over docker-compose.yml, names from
# tests/analytics/tenancy.env): tenant A's rows never reach tenant B's viewer, B's own row reaches B, the platform admin
# sees both tenants' rows with their tenantId, and tenant B's removed record on platform.tenant.v1 (as the registry writes
# it at the end of an offboarding) leaves no row of B in raw and report within 150 s, while A's rows stay.
#
# Usage: bash tests/analytics/up.sh <demo dir> [--tenancy]      (demo or demo-servlet)
# Compose project elioo-analytics-smoke. Every host port can be set from the environment; the defaults (562xx, 582xx, 592xx)
# stay clear of the other smokes. Every API call goes to app.localhost or acme.localhost on the gateway's port, with
# curl --resolve to 127.0.0.1; tokens come from tests/lib/demo-auth.sh (single tenant) or tests/tenancy/lib/registry.sh
# ($TENANT_TOKEN_FN, with --tenancy).
# Images, all built here under :smoke tags (elioo-analytics-smoke-appointment, -analytics, -connect, -gateway,
# -flags-server, -keycloak-overlay; with --tenancy also -tenant-registry and -reporting, which the tenancy overlay's migrators
# and the tenant seed need): the audit service and the telemetry stack are not started, so the audit image is not built. On
# exit the stack and its volumes are removed, then the images (SMOKE_KEEP_IMAGES=1 keeps them; SMOKE_KEEP_STACK=1 leaves the
# stack up to look into a failure; SMOKE_PRUNE_BUILD_CACHE=1 also prunes Docker's build cache). Pulled base images are never
# removed. The 5 GB free-disk floor is checked first, before each build and in every wait. SMOKE_TELEMETRY=1 also starts
# the telemetry backend (lgtm, otel-collector) and the Kafka UI, which nothing here reads and which are left out by default.
# Each check prints "== <name>"; a failure prints "FAIL: <name>: <detail>" and the last 80 lines of the service's log.
set -euo pipefail
TENANCY=0
[ $# -ge 1 ] || { echo "usage: $0 <demo dir (demo or demo-servlet)> [--tenancy]" >&2; exit 2; }
DEMO_DIR=$1; shift
while [ $# -gt 0 ]; do
  case $1 in
    --tenancy) TENANCY=1; shift ;;
    *) echo "usage: $0 <demo dir (demo or demo-servlet)> [--tenancy]" >&2; exit 2 ;;
  esac
done
[ -f "$DEMO_DIR/docker-compose.yml" ] || { echo "usage: $0 <demo dir (demo or demo-servlet)> [--tenancy]" >&2; exit 2; }
HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/../.." && pwd)
cd "$DEMO_DIR"
DEMO=$(basename "$PWD")
PROJECT=elioo-analytics-smoke

COMPOSE_FILES=(-f docker-compose.yml)
if [ "$TENANCY" = 1 ]; then
  [ -f docker-compose.tenancy.yml ] || { echo "usage: $0: $DEMO has no docker-compose.tenancy.yml" >&2; exit 2; }
  # shellcheck source=tests/analytics/tenancy.env
  . "$HERE/tenancy.env"
  # shellcheck disable=SC2206 # one word per argument
  COMPOSE_FILES=($TENANCY_COMPOSE_FILES)
fi

export GATEWAY_PORT=${GATEWAY_PORT:-58210} GATEWAY_MANAGEMENT_PORT=${GATEWAY_MANAGEMENT_PORT:-58211} \
  KEYCLOAK_PORT=${KEYCLOAK_PORT:-58212} KAFKA_UI_PORT=${KAFKA_UI_PORT:-58213} FLAGS_PORT=${FLAGS_PORT:-58214} \
  AUDIT_PORT=${AUDIT_PORT:-58215} CONNECT_PORT=${CONNECT_PORT:-58216} TENANT_REGISTRY_PORT=${TENANT_REGISTRY_PORT:-58217} \
  POSTGRES_PORT=${POSTGRES_PORT:-56221} REPORTING_POSTGRES_PORT=${REPORTING_POSTGRES_PORT:-56222} \
  ANALYTICS_POSTGRES_PORT=${ANALYTICS_POSTGRES_PORT:-56223} HOSP_POSTGRES_PORT=${HOSP_POSTGRES_PORT:-56224} \
  FLAGS_DB_PORT=${FLAGS_DB_PORT:-56225} AUDIT_POSTGRES_PORT=${AUDIT_POSTGRES_PORT:-56226} KAFKA_PORT=${KAFKA_PORT:-59221} \
  OTLP_GRPC_PORT=${OTLP_GRPC_PORT:-54337} OTLP_HTTP_PORT=${OTLP_HTTP_PORT:-54338} GRAFANA_PORT=${GRAFANA_PORT:-53010} \
  TEMPO_PORT=${TEMPO_PORT:-53210} PROMETHEUS_PORT=${PROMETHEUS_PORT:-59110}
export DEMO_USER_PASSWORD=${DEMO_USER_PASSWORD:-Demo-Local-Pass-1}
export IMAGE=elioo-analytics-smoke-appointment:smoke ANALYTICS_IMAGE=elioo-analytics-smoke-analytics:smoke \
  CONNECT_IMAGE=elioo-analytics-smoke-connect:smoke GATEWAY_IMAGE=elioo-analytics-smoke-gateway:smoke \
  FLAGS_SERVER_IMAGE=elioo-analytics-smoke-flags-server:smoke KEYCLOAK_OVERLAY_IMAGE=elioo-analytics-smoke-keycloak-overlay:smoke
SMOKE_IMAGES=("$IMAGE" "$ANALYTICS_IMAGE" "$CONNECT_IMAGE" "$GATEWAY_IMAGE" "$FLAGS_SERVER_IMAGE" "$KEYCLOAK_OVERLAY_IMAGE")
if [ "$TENANCY" = 1 ]; then
  export TENANT_REGISTRY_IMAGE=elioo-analytics-smoke-tenant-registry:smoke REPORTING_IMAGE=elioo-analytics-smoke-reporting:smoke
  SMOKE_IMAGES+=("$TENANT_REGISTRY_IMAGE" "$REPORTING_IMAGE")
fi

WORK=$(mktemp -d)
compose() { docker compose -p "$PROJECT" "${COMPOSE_FILES[@]}" "$@"; }
cleanup() {
  [ "${SMOKE_KEEP_STACK:-0}" = 1 ] || compose down -v --remove-orphans >/dev/null 2>&1 || true
  [ "${SMOKE_KEEP_IMAGES:-0}" = 1 ] || docker image rm -f "${SMOKE_IMAGES[@]}" >/dev/null 2>&1 || true
  [ "${SMOKE_PRUNE_BUILD_CACHE:-0}" != 1 ] || docker builder prune -f >/dev/null 2>&1 || true
  rm -rf "$WORK"
}
trap cleanup EXIT
CHECK="startup"
step() { CHECK=$1; echo "== $1"; }
# fail DETAIL [SERVICE...]: the services' last 80 log lines (default: analytics), then "FAIL: <check>: <detail>", last.
fail() {
  local detail=$1; shift
  compose logs --no-color --tail 80 "${@:-analytics}" >&2 2>/dev/null || true
  echo "FAIL: $CHECK: $detail" >&2
  exit 1
}
now_ms() { perl -MTime::HiRes=time -e 'printf "%d\n", time * 1000'; }
# The 5 GB floor, checked first and again in every wait.
disk_ok() {
  local kb; kb=$(df -Pk . | awk 'NR == 2 { print $4 }')
  [ "$kb" -ge $((5 * 1024 * 1024)) ] || { echo "FAIL: $CHECK: under 5 GB free ($((kb / 1024)) MB)" >&2; exit 1; }
}
disk_ok

# shellcheck source=tests/lib/demo-auth.sh
. "$REPO/tests/lib/demo-auth.sh"
AUTH=http://auth.localhost:$GATEWAY_PORT
export DEMO_TOKEN_RESOLVE=auth.localhost:$GATEWAY_PORT:127.0.0.1
if [ "$TENANCY" = 1 ]; then
  export TENANCY_AUTH=$AUTH TENANCY_AUTH_RESOLVE=$DEMO_TOKEN_RESOLVE REGISTRY_URL=http://localhost:$TENANT_REGISTRY_PORT
  # shellcheck source=tests/tenancy/lib/registry.sh
  . "$REPO/$TENANT_TOKEN_LIB"
  # Tenant A's door and tenant B's: a tenant's calls go to its own host; the platform route and analyst1 to app.localhost.
  HOST_A=$TENANT_A_HOST HOST_B=$TENANT_B_HOST
  # The demo's users: tenant A (realm t-acme) has doctor1, patient1 and viewer-acme; tenant B (organization beta of realm
  # demo) has beta-doctor1, beta-patient1 and viewer-beta (tenancy/seed-tenants.sh).
  DOCTOR_A=doctor1 PATIENT_A=patient1 VIEWER_A=viewer-$TENANT_A
  DOCTOR_B=$TENANT_B-doctor1 PATIENT_B=$TENANT_B-patient1 VIEWER_B=viewer-$TENANT_B
else
  export DEMO_TOKEN_URL=$AUTH/realms/demo/protocol/openid-connect/token
  HOST_A=app.localhost
  DOCTOR_A=doctor1 PATIENT_A=patient1 VIEWER_A=viewer1
fi
ADMIN_HOST=app.localhost
R=(--resolve "app.localhost:$GATEWAY_PORT:127.0.0.1" --resolve "auth.localhost:$GATEWAY_PORT:127.0.0.1")
[ "$TENANCY" = 0 ] || R+=(--resolve "$HOST_A:$GATEWAY_PORT:127.0.0.1" --resolve "$HOST_B:$GATEWAY_PORT:127.0.0.1")
APPT=/api/v1/appointment
REPORT=/api/v1/analytics/%s/appointments-per-doctor-day
DAY=$(python3 -c 'import datetime; print(datetime.datetime.now(datetime.timezone.utc).date() + datetime.timedelta(days=1))')

# token SLUG USER: a fresh access token (the step fails without one). SLUG is the tenant (--tenancy) or ignored. Taken into a
# variable first, never inside another command's arguments: there its failure would be lost.
token() {
  local t
  if [ "$TENANCY" = 1 ]; then t=$($TENANT_TOKEN_FN "$1" "$2" || true); else t=$(demo_token "$2" || true); fi
  [ -n "$t" ] || fail "no token for $2" keycloak gateway
  printf '%s' "$t"
}
# analyst1 is a user of the shared realm, in no tenant; plan 3's registry library has no public admin helper, so this uses its
# _tenancy_token.
admin_token() {
  local t
  if [ "$TENANCY" = 1 ]; then t=$(_tenancy_token "$TENANCY_SHARED_REALM" analyst1 || true); else t=$(demo_token analyst1 || true); fi
  [ -n "$t" ] || fail "no token for analyst1" keycloak gateway
  printf '%s' "$t"
}
# call METHOD URL [CURL ARGS...]: prints the status (000: no answer within 30 s); the body in $WORK/body.
call() {
  local method=$1 url=$2; shift 2
  : > "$WORK/body"
  curl -s --max-time 30 "${R[@]}" -X "$method" -o "$WORK/body" -w '%{http_code}' "$url" "$@" || true
}
data_field() { python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["data"][sys.argv[2]])' "$WORK/body" "$1"; }
psql_a() { compose exec -T analytics-postgres psql -U elioo -d analytics -tAc "$1" | tr -d '\r'; }
wait_exit0() {  # $1 the one-shot service, $2 seconds
  local state="" i
  for i in $(seq 1 "$2"); do
    state=$(compose ps -a --format '{{.State}} {{.ExitCode}}' "$1" 2>/dev/null || true)
    case $state in "exited 0") echo "$1 exited 0"; return ;; exited*) fail "$1 exited: $state" "$1" ;; esac
    [ $((i % 10)) -ne 0 ] || disk_ok
    sleep 1
  done
  fail "$1 did not finish in $2 s ($state)" "$1"
}

# report ROLE HOST TOKEN: the report's status; the body in $WORK/body.
report() {
  local url; url="http://$2:$GATEWAY_PORT$(printf "$REPORT" "$1")?from=$DAY&to=$DAY"
  call GET "$url" -H "Authorization: Bearer $3"
}
# rows: the last report's rows, one line each: "<doctorId> <appointments> <tenantId or ->". A body that is not
# {"data": [...]} prints "!bad-body <start of the body>" instead (never an empty answer by accident).
rows() {
  python3 -c '
import json, sys
body = ""
try:
    body = open(sys.argv[1]).read()
    data = json.loads(body)["data"]
    if not isinstance(data, list):
        raise ValueError("data is not a list")
    out = ["%s %s %s" % (r["doctorId"], r["appointments"], r.get("tenantId", "-")) for r in data]
except Exception:
    out = ["!bad-body " + " ".join(body[:100].split())]
if out:
    print("\n".join(out))' "$WORK/body" 2>/dev/null || echo "!bad-body"
}
# until_rows SECONDS WHAT ROLE HOST TOKEN WANT...: the viewer's rows for DAY equal WANT (lines "<doctorId> <appointments>
# [<tenantId>]", any order; none: an empty report) within SECONDS (polled every 5 s); prints the seconds taken.
until_rows() {
  local secs=$1 what=$2 role=$3 host=$4 tok=$5 got want from; shift 5
  want=$(printf '%s\n' "$@" | sed '/^$/d' | sort)
  from=$(now_ms)
  while :; do
    status=$(report "$role" "$host" "$tok")
    got=$(rows | sed 's/ -$//' | sort)
    case $got in "!bad-body"*) status="$status (bad body)" ;; esac
    if [ "$status" = 200 ] && [ "$got" = "$want" ]; then
      REACHED=$(( ($(now_ms) - from) / 1000 ))
      echo "$what: [$(printf '%s' "$want" | tr '\n' ';')] after $REACHED s"; return
    fi
    [ $(( $(now_ms) - from )) -lt $((secs * 1000)) ] \
      || fail "$what: still $status [$(printf '%s' "$got" | tr '\n' ';')], not [$(printf '%s' "$want" | tr '\n' ';')], after $secs s: $(head -c 300 "$WORK/body")" analytics kafka-connect
    disk_ok
    sleep 5
  done
}
# connector_state NAME: "<connector state> <task states>" from Connect's status API on its host port.
connector_state() {
  curl -s --max-time 10 "http://localhost:$CONNECT_PORT/connectors/$1/status" | python3 -c '
import json, sys
s = json.load(sys.stdin)
print(s["connector"]["state"], *[t["state"] for t in s["tasks"]])' 2>/dev/null || echo "none"
}
# register_profile SLUG HOST USER PATH BODY: POST of a profile through the gateway (retried for up to 180 s while the services start).
register_profile() {
  local slug=$1 host=$2 user=$3 path=$4 body=$5 t from; from=$(now_ms)
  while :; do
    t=$(token "$slug" "$user") || exit 1
    status=$(call POST "http://$host:$GATEWAY_PORT$APPT/$path" -H "Authorization: Bearer $t" \
      -H 'Content-Type: application/json' -d "$body")
    case $status in 000 | 502 | 503 | 504) ;; *) break ;; esac
    [ $(( $(now_ms) - from )) -lt 180000 ] || break
    disk_ok
    sleep 2
  done
  [ "$status" = 201 ] || fail "POST /$path as $user answered $status: $(head -c 300 "$WORK/body")" appointment gateway
}
# book SLUG HOST PATIENT DOCTOR: prints "<appointment id> <patient id>".
book() {
  local t; t=$(token "$1" "$3") || exit 1
  status=$(call POST "http://$2:$GATEWAY_PORT$APPT/patient/appointments" -H "Authorization: Bearer $t" \
    -H 'Content-Type: application/json' -H "Idempotency-Key: $(uuidgen)" \
    -d "{ \"doctorId\": \"$4\", \"startsAt\": \"${DAY}T10:00:00Z\", \"reason\": \"Analytics smoke\" }")
  [ "$status" = 201 ] || fail "booking as $3 answered $status: $(head -c 300 "$WORK/body")" appointment gateway
  local id pid
  id=$(data_field id) || true; pid=$(data_field patientId) || true
  printf '%s %s' "$id" "$pid"
}

echo "== startup: images, compose up, one-shots, the gateway ready"
if [ "${SMOKE_KEEP_STACK:-0}" != 1 ]; then compose down -v --remove-orphans >/dev/null 2>&1 || true; fi
build() { "$@" >>"$WORK/build.log" 2>&1 || { tail -30 "$WORK/build.log" >&2; fail "build failed: $*" gateway; }; }
build bash "$REPO/scripts/build-gateway.sh" --image "$GATEWAY_IMAGE"
disk_ok
build bash "$REPO/scripts/build-flags-server.sh" --image "$FLAGS_SERVER_IMAGE"
disk_ok
build bash "$REPO/scripts/build-connect-image.sh" --image "$CONNECT_IMAGE"
[ "$TENANCY" = 0 ] || { disk_ok; build bash "$REPO/scripts/build-tenant-registry.sh" --image "$TENANT_REGISTRY_IMAGE"; }
disk_ok
if [ "$TENANCY" = 1 ]; then
  build compose build appointment reporting analytics overlay
else
  build compose build appointment analytics overlay
fi
disk_ok
services=(gateway appointment analytics connect-register)
[ "$TENANCY" = 0 ] || services+=(tenant-seed)
[ "${SMOKE_TELEMETRY:-0}" != 1 ] || services+=(lgtm otel-collector kafka-ui)
compose up -d --no-build "${services[@]}" >"$WORK/up.log" 2>&1 || { cat "$WORK/up.log" >&2; fail "compose up failed" gateway seed overlay; }
wait_exit0 overlay 240
wait_exit0 seed 120
[ "$TENANCY" = 0 ] || wait_exit0 tenant-seed 300
wait_exit0 connect-register 420
from=$(now_ms) health=""
while :; do
  health=$(curl -s --max-time 5 "http://localhost:$GATEWAY_MANAGEMENT_PORT/actuator/health/readiness" || true)
  if python3 -c '
import json, sys
h = json.loads(sys.argv[1]); t = h.get("components", {}).get("tenantRegistry", {})
tenancy = sys.argv[2] == "1"
ok = h.get("status") == "UP" and (not tenancy or (t.get("status") == "UP" and t.get("details", {}).get("tenants") == 4))
sys.exit(0 if ok else 1)' "$health" "$TENANCY" 2>/dev/null; then
    echo "gateway ready"; break
  fi
  [ $(( $(now_ms) - from )) -lt 180000 ] || fail "the gateway's readiness is not UP: ${health:-no answer}" gateway
  disk_ok
  sleep 1
done
if [ "$TENANCY" = 1 ]; then
  tenant_token_init demo t-acme || fail "could not read the conformance clients' secrets with kcadm.sh" keycloak
else
  demo_token_init || fail "could not read the conformance client's secret with kcadm.sh" keycloak
fi

step connectors_running
sources="analytics-source-appointment"; NSOURCES=1
[ "$TENANCY" = 0 ] || { sources="$sources analytics-source-appointment-$TENANT_OWN_DB_ALIAS"; NSOURCES=2; }
for name in $sources analytics-sink-appointment; do
  state=$(connector_state "$name")
  case $state in *FAILED* | *PAUSED*) fail "connector $name is [$state]" kafka-connect ;; esac
  # the connector and at least one task, every word RUNNING
  # shellcheck disable=SC2086 # one word per state
  set -- $state
  [ $# -ge 2 ] || fail "connector $name is [$state], not RUNNING with a RUNNING task" kafka-connect connect-register
  for word in "$@"; do
    [ "$word" = RUNNING ] || fail "connector $name is [$state], not RUNNING with its tasks RUNNING" kafka-connect connect-register
  done
  echo "$name: $state"
done

step booking_reaches_the_report
register_profile "${TENANT_A:-}" "$HOST_A" "$DOCTOR_A" doctor/me '{"fullName":"Dr. Analytics Smoke","specialty":"Cardiology"}'
DOCTOR_ID=$(data_field id) || fail "the doctor profile answer has no id: $(head -c 300 "$WORK/body")" appointment gateway
register_profile "${TENANT_A:-}" "$HOST_A" "$PATIENT_A" patient/me '{"fullName":"Analytics Smoke Patient","dateOfBirth":"1990-04-12"}'
booked=$(book "${TENANT_A:-}" "$HOST_A" "$PATIENT_A" "$DOCTOR_ID") || exit 1
read -r APPT_ID PATIENT_ID <<<"$booked" || true
[ -n "${APPT_ID:-}" ] && [ -n "${PATIENT_ID:-}" ] || fail "booking answer has no id/patientId: $booked" appointment gateway
echo "doctor=$DOCTOR_ID patient=$PATIENT_ID appointment=$APPT_ID day=$DAY"
VT=$(token "${TENANT_A:-}" "$VIEWER_A") || exit 1
until_rows 150 "$VIEWER_A on $HOST_A" analytics-viewer "$HOST_A" "$VT" "$DOCTOR_ID 1"
echo "booking_reaches_the_report: $REACHED s"

if [ "$TENANCY" = 1 ]; then
  step tenant_rows_are_isolated
  TB=$(token "$TENANT_B" "$VIEWER_B") || exit 1
  # A negative check: one request, not polled.
  status=$(report analytics-viewer "$HOST_B" "$TB")
  [ "$status" = 200 ] || fail "$VIEWER_B on $HOST_B answered $status, not 200: $(head -c 300 "$WORK/body")" gateway analytics
  got=$(rows)
  [ -z "$got" ] || fail "$VIEWER_B on $HOST_B: rows [$(printf '%s' "$got" | tr '\n' ';')], not an empty data list" analytics
  echo "$VIEWER_B on $HOST_B: 200, data []"
fi

step patient_cannot_read_analytics
PT=$(token "${TENANT_A:-}" "$PATIENT_A") || exit 1
status=$(report analytics-viewer "$HOST_A" "$PT")
[ "$status" = 403 ] || fail "$PATIENT_A on the viewer route answered $status, not 403: $(head -c 300 "$WORK/body")" gateway analytics
echo "$PATIENT_A: 403"

step raw_has_no_unlisted_column
cols=$(psql_a "select count(*) from information_schema.columns where table_schema = 'raw' and table_name = 'appointment_appointment'") \
  || fail "psql on the analytics database failed (columns)" analytics-postgres
[ "${cols:-0}" -gt 0 ] || fail "raw.appointment_appointment has no columns [$cols]: the table is missing" analytics-postgres kafka-connect
reason=$(psql_a "select count(*) from information_schema.columns where table_schema = 'raw' and table_name = 'appointment_appointment' and column_name = 'reason'") \
  || fail "psql on the analytics database failed (reason)" analytics-postgres
[ "$reason" = 0 ] || fail "raw.appointment_appointment has a column reason" analytics-postgres
echo "raw.appointment_appointment: $cols columns, none named reason"

step patient_id_is_hashed
stored=$(psql_a "select patient_id from raw.appointment_appointment where id::text = '$APPT_ID'") \
  || fail "psql on the analytics database failed (patient_id)" analytics-postgres
printf '%s' "$stored" | grep -Eq '^[0-9a-f]{64}$' || fail "raw patient_id is [$stored], not 64 lowercase hex characters" analytics-postgres
[ "$stored" != "$PATIENT_ID" ] || fail "raw patient_id equals the patient's id" analytics-postgres
echo "patient_id $stored (the patient's id is $PATIENT_ID)"

if [ "$TENANCY" = 1 ]; then
  step tenant_b_sees_its_own
  register_profile "$TENANT_B" "$HOST_B" "$DOCTOR_B" doctor/me '{"fullName":"Dr. Beta Smoke","specialty":"Cardiology"}'
  DOCTOR_B_ID=$(data_field id) || fail "the beta doctor profile answer has no id: $(head -c 300 "$WORK/body")" appointment gateway
  register_profile "$TENANT_B" "$HOST_B" "$PATIENT_B" patient/me '{"fullName":"Beta Smoke Patient","dateOfBirth":"1991-05-13"}'
  booked=$(book "$TENANT_B" "$HOST_B" "$PATIENT_B" "$DOCTOR_B_ID") || exit 1
  read -r B_APPT_ID B_PATIENT_ID <<<"$booked" || true
  [ -n "${B_APPT_ID:-}" ] && [ -n "${B_PATIENT_ID:-}" ] || fail "booking answer has no id/patientId: $booked" appointment gateway
  TB=$(token "$TENANT_B" "$VIEWER_B") || exit 1
  until_rows 150 "$VIEWER_B on $HOST_B" analytics-viewer "$HOST_B" "$TB" "$DOCTOR_B_ID 1"
  VT=$(token "$TENANT_A" "$VIEWER_A") || exit 1
  until_rows 30 "$VIEWER_A still sees only its own doctor" analytics-viewer "$HOST_A" "$VT" "$DOCTOR_ID 1"

  step admin_sees_both_tenants
  AT=$(admin_token) || exit 1
  until_rows 150 "analyst1 on the platform route" analytics-admin "$ADMIN_HOST" "$AT" "$DOCTOR_ID 1 $TENANT_A" "$DOCTOR_B_ID 1 $TENANT_B"
fi

step admin_reads_too
AT=$(admin_token) || exit 1
status=$(report analytics-admin "$ADMIN_HOST" "$AT")
[ "$status" = 200 ] || fail "analyst1 on the admin route answered $status, not 200: $(head -c 300 "$WORK/body")" gateway analytics
echo "analyst1: 200"

step cancel_leaves_the_report
CT=$(token "${TENANT_A:-}" "$PATIENT_A") || exit 1
status=$(call POST "http://$HOST_A:$GATEWAY_PORT$APPT/patient/appointments/$APPT_ID/cancel" -H "Authorization: Bearer $CT")
[ "$status" = 200 ] || fail "the cancel answered $status: $(head -c 300 "$WORK/body")" appointment gateway
VT=$(token "${TENANT_A:-}" "$VIEWER_A") || exit 1
until_rows 150 "$VIEWER_A after the cancel" analytics-viewer "$HOST_A" "$VT"
if [ "$TENANCY" = 1 ]; then
  TB=$(token "$TENANT_B" "$VIEWER_B") || exit 1
  until_rows 30 "$VIEWER_B keeps its own row" analytics-viewer "$HOST_B" "$TB" "$DOCTOR_B_ID 1"
fi

step heartbeat_is_fresh
fresh=$(psql_a "select count(*) from raw.appointment_cdc_heartbeat where beat_at > now() - interval '90 seconds'") \
  || fail "psql on the analytics database failed (heartbeat)" analytics-postgres
[ "${fresh:-0}" -eq "$NSOURCES" ] || fail "raw.appointment_cdc_heartbeat has [$fresh] rows within 90 s, not $NSOURCES (latest: $(psql_a 'select max(beat_at) from raw.appointment_cdc_heartbeat'))" \
  analytics-postgres kafka-connect
echo "heartbeat rows within 90 s: $fresh"

if [ "$TENANCY" = 1 ]; then
  step offboarding_erases_the_tenant
  # As production offboards (P52, R19): B's removed record on platform.tenant.v1, as the registry's last offboarding step
  # writes it (TenantEvents: key the slug, value B's record with status removed, the ce_* headers and tenant-id); analytics'
  # TenantRemovedListener deletes B's rows from raw, the source table and the report, and A's rows stay. The record is B's
  # last one on the topic with its status and updatedAt changed: the registry's own offboard cannot finish here, as its
  # delete-audit-with-data step waits for the audit service, which this smoke does not start.
  # tenant_rows SLUG: the tenant's rows in raw (appointments), the report's source table and the report.
  tenant_rows() {
    psql_a "select (select count(*) from raw.appointment_appointment where tenant_id = '$1')
      + (select count(*) from report.appointments_per_doctor_day_src where tenant_id = '$1')
      + (select count(*) from report.appointments_per_doctor_day where tenant_id = '$1')"
  }
  b_rows=$(tenant_rows "$TENANT_B") || fail "psql on the analytics database failed ($TENANT_B's rows)" analytics-postgres
  a_rows=$(tenant_rows "$TENANT_A") || fail "psql on the analytics database failed ($TENANT_A's rows)" analytics-postgres
  [ "${b_rows:-0}" -gt 0 ] || fail "$TENANT_B has no row in raw and report before the offboard [$b_rows]" analytics-postgres
  last=$(compose exec -T kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server kafka:9092 \
    --topic platform.tenant.v1 --from-beginning --formatter-property print.key=true --timeout-ms 10000 2>/dev/null \
    | awk -F '\t' -v k="$TENANT_B" '$1 == k { v = $2 } END { print v }' || true)
  [ -n "$last" ] || fail "no record of $TENANT_B on platform.tenant.v1" kafka tenant-registry
  # One line for the console producer: "<headers>\t<key>\t<value>", the headers "name:value,...".
  removed=$(python3 -c '
import datetime, json, sys, uuid
slug, record = sys.argv[1], json.loads(sys.argv[2])
now = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%fZ")
record["status"], record["updatedAt"] = "removed", now
headers = [("ce_specversion", "1.0"), ("ce_id", str(uuid.uuid4())), ("ce_type", "platform.tenant.removed"),
           ("ce_source", "/tenant-registry"), ("ce_time", now), ("content-type", "application/json"), ("tenant-id", slug)]
print(",".join(k + ":" + v for k, v in headers) + "\t" + slug + "\t" + json.dumps(record, separators=(",", ":")))' \
    "$TENANT_B" "$last") || fail "$TENANT_B's last record on platform.tenant.v1 is no JSON object" kafka
  printf '%s\n' "$removed" | compose exec -T kafka /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server kafka:9092 \
    --topic platform.tenant.v1 --reader-property parse.key=true --reader-property parse.headers=true >/dev/null \
    || fail "could not write $TENANT_B's removed record on platform.tenant.v1" kafka
  echo "$TENANT_B's removed record written on platform.tenant.v1 ($b_rows rows in raw and report)"
  from=$(now_ms) rows_left=""
  while :; do
    rows_left=$(tenant_rows "$TENANT_B" || true)
    [ "$rows_left" = 0 ] && { echo "$TENANT_B's $b_rows rows gone after $(( ($(now_ms) - from) / 1000 )) s"; break; }
    [ $(( $(now_ms) - from )) -lt 150000 ] \
      || fail "$TENANT_B still has [${rows_left:-?}] rows in raw and report 150 s after its removed record (dead-lettered?)" analytics
    disk_ok
    sleep 5
  done
  a_now=$(tenant_rows "$TENANT_A") || fail "psql on the analytics database failed ($TENANT_A's rows)" analytics-postgres
  [ "$a_now" = "$a_rows" ] || fail "$TENANT_A has [$a_now] rows in raw and report after $TENANT_B's removal, not [$a_rows]" analytics
  echo "$TENANT_A keeps its $a_rows rows"
fi

echo "SMOKE OK"
