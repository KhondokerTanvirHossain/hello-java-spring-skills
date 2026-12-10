#!/usr/bin/env bash
# The tenancy --up smoke (P51, scripts/build-gateway.sh --up --tenancy): a demo with its tenancy overlay
# (docker-compose.yml + docker-compose.tenancy.yml: the tenant registry, the migrators, hosp's own database and the four
# tenants of tenancy/tenants/), driven end to end through the gateway: where each tenant's schemas were placed; that
# tenants never see each other's rows; that a caller's own tenant header is ignored; host and mode mismatches; the
# api-client path with X-Subject-Ref; the per-tenant rate limit; a realm tenant's web sign-in from the host; suspension;
# the activity record's tenant; and offboarding to removed, schemas and roles gone.
#
# Usage: bash tests/tenancy/up.sh <demo dir>      (demo or demo-servlet)
# Compose project elioo-tn-smoke-<demo>, with both compose files; every host port is moved off the demo's defaults
# (GATEWAY_PORT=58080, GATEWAY_MANAGEMENT_PORT=58081, TENANT_REGISTRY_PORT=58295, ...), so a demo can run beside it.
# Every call to the gateway goes to app.localhost, api.localhost, auth.localhost, acme.localhost or hosp.localhost with
# curl --resolve to 127.0.0.1.
# Images: scripts/build-demo-images.sh builds them first under elioo-tn-smoke-* tags, removed again at the end
# (SMOKE_KEEP_IMAGES=1 keeps them; SMOKE_IMAGES_PREBUILT=1 skips the build and runs the tags in the environment, or the
# demo's own). Pulled base images are never removed. The stack and its volumes are removed on exit (SMOKE_KEEP_STACK=1
# leaves them up to look into a failure).
# Not started unless SMOKE_TELEMETRY=1: the telemetry backend (lgtm, otel-collector) and the Kafka UI. No step here reads
# them (tests/gateway/up.sh proves telemetry), and their images alone are 3.4 GB, which with the four tenants' stack takes
# a machine with 10 GB free under the 5 GB floor; the services' OTLP exports to the absent collector fail quietly.
# Each step prints "== <step>"; a failure prints "FAIL: <reason>" and the last 80 lines of the service's log.
set -euo pipefail
[ $# -eq 1 ] && [ -f "$1/docker-compose.yml" ] && [ -f "$1/docker-compose.tenancy.yml" ] \
  || { echo "usage: $0 <demo dir (demo or demo-servlet)>" >&2; exit 2; }
HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/../.." && pwd)
cd "$1"
DEMO=$(basename "$PWD")
PROJECT=elioo-tn-smoke-$DEMO

export GATEWAY_PORT=${GATEWAY_PORT:-58080} GATEWAY_MANAGEMENT_PORT=${GATEWAY_MANAGEMENT_PORT:-58081} \
  KEYCLOAK_PORT=${KEYCLOAK_PORT:-58280} POSTGRES_PORT=${POSTGRES_PORT:-56433} \
  REPORTING_POSTGRES_PORT=${REPORTING_POSTGRES_PORT:-56434} KAFKA_PORT=${KAFKA_PORT:-59294} \
  KAFKA_UI_PORT=${KAFKA_UI_PORT:-58285} FLAGS_PORT=${FLAGS_PORT:-58291} FLAGS_DB_PORT=${FLAGS_DB_PORT:-56435} \
  AUDIT_PORT=${AUDIT_PORT:-58290} AUDIT_POSTGRES_PORT=${AUDIT_POSTGRES_PORT:-56436} \
  OTLP_GRPC_PORT=${OTLP_GRPC_PORT:-54317} OTLP_HTTP_PORT=${OTLP_HTTP_PORT:-54318} GRAFANA_PORT=${GRAFANA_PORT:-53000} \
  TEMPO_PORT=${TEMPO_PORT:-53200} PROMETHEUS_PORT=${PROMETHEUS_PORT:-59090} \
  HOSP_POSTGRES_PORT=${HOSP_POSTGRES_PORT:-56437} TENANT_REGISTRY_PORT=${TENANT_REGISTRY_PORT:-58295}
export DEMO_USER_PASSWORD=${DEMO_USER_PASSWORD:-Demo-Local-Pass-1}
if [ "${SMOKE_IMAGES_PREBUILT:-0}" != 1 ]; then
  export GATEWAY_IMAGE=elioo-tn-smoke-gateway:$DEMO FLAGS_SERVER_IMAGE=elioo-tn-smoke-flags-server:$DEMO \
    AUDIT_IMAGE=elioo-tn-smoke-audit:$DEMO IMAGE=elioo-tn-smoke-appointment:$DEMO \
    REPORTING_IMAGE=elioo-tn-smoke-reporting:$DEMO KEYCLOAK_OVERLAY_IMAGE=elioo-tn-smoke-keycloak-overlay:$DEMO \
    TENANT_REGISTRY_IMAGE=elioo-tn-smoke-tenant-registry:$DEMO \
    ANALYTICS_IMAGE=elioo-tn-smoke-analytics:$DEMO CONNECT_IMAGE=elioo-tn-smoke-kafka-connect:$DEMO
fi

APP=http://app.localhost:$GATEWAY_PORT
APIH=http://api.localhost:$GATEWAY_PORT
AUTH=http://auth.localhost:$GATEWAY_PORT
ACME=http://acme.localhost:$GATEWAY_PORT
HOSP=http://hosp.localhost:$GATEWAY_PORT
APPT=/api/v1/appointment
R=(--resolve "app.localhost:$GATEWAY_PORT:127.0.0.1" --resolve "api.localhost:$GATEWAY_PORT:127.0.0.1"
  --resolve "auth.localhost:$GATEWAY_PORT:127.0.0.1" --resolve "acme.localhost:$GATEWAY_PORT:127.0.0.1"
  --resolve "hosp.localhost:$GATEWAY_PORT:127.0.0.1")
WORK=$(mktemp -d)

compose() { docker compose -p "$PROJECT" -f docker-compose.yml -f docker-compose.tenancy.yml "$@"; }
cleanup() {
  # SMOKE_KEEP_STACK=1 leaves the stack up to look into a failure (docker compose -p <project> -f ... down -v after).
  [ "${SMOKE_KEEP_STACK:-0}" = 1 ] || compose down -v --remove-orphans >/dev/null 2>&1 || true
  if [ "${SMOKE_IMAGES_PREBUILT:-0}" != 1 ] && [ "${SMOKE_KEEP_IMAGES:-0}" != 1 ]; then
    docker image rm -f "$GATEWAY_IMAGE" "$FLAGS_SERVER_IMAGE" "$AUDIT_IMAGE" "$IMAGE" "$REPORTING_IMAGE" \
      "$KEYCLOAK_OVERLAY_IMAGE" "$TENANT_REGISTRY_IMAGE" "$ANALYTICS_IMAGE" "$CONNECT_IMAGE" >/dev/null 2>&1 || true
  fi
  rm -rf "$WORK"
}
trap cleanup EXIT
step() { echo "== $*"; }
# fail REASON [SERVICE...]: the services' last 80 log lines (default: the gateway's), then the reason, last.
fail() {
  local reason=$1; shift
  compose logs --no-color --tail 80 "${@:-gateway}" >&2 2>/dev/null || true
  echo "FAIL: $reason" >&2
  exit 1
}
now_ms() { perl -MTime::HiRes=time -e 'printf "%d\n", time * 1000'; }
free_kb() { df -Pk . | awk 'NR == 2 { print $4 }'; }
# The 5 GB floor, checked first and again in every wait.
disk_ok() {
  local kb; kb=$(free_kb)
  [ "$kb" -ge $((5 * 1024 * 1024)) ] || { echo "FAIL: under 5 GB free ($((kb / 1024)) MB)" >&2; exit 1; }
}
disk_ok

# shellcheck source=tests/lib/demo-auth.sh
. "$REPO/tests/lib/demo-auth.sh"
# Tokens through the gateway's auth host, as a mobile app gets them; the registry on its host port.
export DEMO_TOKEN_RESOLVE=auth.localhost:$GATEWAY_PORT:127.0.0.1
export TENANCY_AUTH=$AUTH TENANCY_AUTH_RESOLVE=$DEMO_TOKEN_RESOLVE REGISTRY_URL=http://localhost:$TENANT_REGISTRY_PORT
# shellcheck source=tests/tenancy/lib/registry.sh
. "$REPO/tests/tenancy/lib/registry.sh"

# call METHOD URL [CURL ARGS...]: prints the status (000: no answer within 30 s); the body in $WORK/body, the headers
# in $WORK/headers.
call() {
  local method=$1 url=$2; shift 2
  : > "$WORK/body"; : > "$WORK/headers"
  curl -s --max-time 30 "${R[@]}" -X "$method" -o "$WORK/body" -D "$WORK/headers" -w '%{http_code}' "$url" "$@" || true
}
header() { { grep -i "^$1:" "$WORK/headers" || true; } | head -1 | cut -d: -f2- | tr -d '\r' | sed 's/^ *//'; }
# The envelope's error code (the first "code" in the body), empty when there is none.
code_of() { grep -o '"code":"[A-Za-z0-9_]*"' "$WORK/body" 2>/dev/null | head -1 | cut -d'"' -f4 || true; }
data_field() { python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["data"][sys.argv[2]])' "$WORK/body" "$1"; }
# expect WANT WHAT [SERVICE...]: the last call's status must be WANT.
expect() { [ "$status" = "$1" ] || fail "$2 answered $status: $(head -c 400 "$WORK/body")" "${@:3}"; }
# expect_code STATUS CODE WHAT [SERVICE...]: the last call answered STATUS with the envelope's CODE.
expect_code() {
  [ "$status" = "$1" ] && [ "$(code_of)" = "$2" ] \
    || fail "$3 answered $status $(code_of), not $1 $2: $(head -c 400 "$WORK/body")" "${@:4}"
}
# The doctors' names of the last answer (GET /patient/doctors), sorted, one line.
doctor_names() {
  python3 -c 'import json,sys; print(", ".join(sorted(d["fullName"] for d in json.load(open(sys.argv[1]))["data"])))' \
    "$WORK/body" 2>/dev/null || echo "?"
}
# token SLUG USER: a fresh token of USER for the tenant SLUG (tests/tenancy/lib/registry.sh), or the step fails. Take it
# into a variable first (t=$(token ...)), never inside another command's argument: there its failure would be lost and
# the call would go out with "Bearer " alone, which an expected 401 would let pass.
token() {
  local t; t=$(tenant_token "$1" "$2" || true)
  [ -n "$t" ] || fail "no token for $2 of tenant $1" keycloak tenant-registry
  printf '%s' "$t"
}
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
# psql SERVICE DATABASE SQL: one value, as the server's superuser.
psql_in() { compose exec -T "$1" psql -U elioo -d "$2" -tAc "$3" | tr -d '\r'; }
tenant_schemas() { psql_in "$1" "$2" "select string_agg(nspname, ' ' order by nspname) from pg_namespace where nspname like 't\_%'"; }
# until_status SECONDS STATUS CODE WHAT URL [CURL ARGS...]: the call answers STATUS CODE within SECONDS.
until_status() {
  local secs=$1 want=$2 want_code=$3 what=$4 url=$5 from; shift 5
  from=$(now_ms)
  while :; do
    status=$(call GET "$url" "$@")
    if [ "$status" = "$want" ] && [ "$(code_of)" = "$want_code" ]; then
      echo "$what: $want $want_code after $(( $(now_ms) - from )) ms"; return
    fi
    [ $(( $(now_ms) - from )) -lt $((secs * 1000)) ] \
      || fail "$what answered $status $(code_of), not $want $want_code, after $secs s: $(head -c 300 "$WORK/body")"
    sleep 1
  done
}

step "1. startup: images, compose up, overlay, seed and tenant-seed exit 0, the gateway ready with 4 tenants"
if [ "${SMOKE_IMAGES_PREBUILT:-0}" != 1 ]; then
  BUILD_TENANT_REGISTRY=1 bash "$REPO/scripts/build-demo-images.sh" "$PWD" || fail "scripts/build-demo-images.sh failed"
fi
disk_ok
compose down -v --remove-orphans >/dev/null 2>&1 || true
services=$(compose config --services)
[ "${SMOKE_TELEMETRY:-0}" = 1 ] || services=$(printf '%s\n' "$services" | grep -vxE 'lgtm|otel-collector|kafka-ui')
# shellcheck disable=SC2086 # one word per service
compose up -d --no-build $services >"$WORK/up.log" 2>&1 || { cat "$WORK/up.log" >&2; fail "compose up failed" gateway seed overlay; }
wait_exit0 overlay 240
wait_exit0 seed 120
wait_exit0 tenant-seed 300
from=$(now_ms) health=""
while :; do
  health=$(curl -s "http://localhost:$GATEWAY_MANAGEMENT_PORT/actuator/health/readiness" || true)
  if python3 -c '
import json, sys
h = json.loads(sys.argv[1]); t = h.get("components", {}).get("tenantRegistry", {})
sys.exit(0 if h.get("status") == "UP" and t.get("status") == "UP" and t.get("details", {}).get("tenants") == 4 else 1)' \
      "$health" 2>/dev/null; then
    echo "gateway ready: tenantRegistry UP, 4 tenants"; break
  fi
  [ $(( $(now_ms) - from )) -lt 180000 ] || fail "the gateway's readiness is not UP with tenantRegistry UP and 4 tenants: ${health:-no answer}"
  disk_ok
  sleep 1
done

step "2. placement: t_acme, t_beta, t_partner in postgres and reporting-postgres; t_hosp in hosp-postgres only"
for where in "postgres appointment" "reporting-postgres reporting"; do
  set -- $where
  schemas=$(tenant_schemas "$1" "$2")
  [ "$schemas" = "t_acme t_beta t_partner" ] || fail "$1 ($2) holds the tenant schemas [$schemas], not t_acme t_beta t_partner" "$1"
  echo "$1/$2: $schemas"
done
for db in appointment reporting; do
  schemas=$(tenant_schemas hosp-postgres "$db")
  [ "$schemas" = t_hosp ] || fail "hosp-postgres ($db) holds the tenant schemas [$schemas], not t_hosp" hosp-postgres
  echo "hosp-postgres/$db: $schemas"
done

step "3. isolation: each tenant's doctor, each tenant's patients see their own doctor only"
tenant_token_init demo t-acme t-hosp || fail "could not read the conformance clients' secrets with kcadm.sh" keycloak
# register SLUG HOST USER NAME: the doctor's profile, through the tenant's door (retried while the services start).
register() {
  local slug=$1 host=$2 user=$3 name=$4 _ t
  for _ in $(seq 1 60); do
    t=$(token "$slug" "$user")
    status=$(call POST "$host$APPT/doctor/me" -H "Authorization: Bearer $t" \
      -H 'Content-Type: application/json' -d "{\"fullName\":\"$name\",\"specialty\":\"Cardiology\"}")
    case $status in 502 | 503 | 504) sleep 2 ;; *) break ;; esac
  done
  expect 201 "POST /doctor/me as $user of $slug on ${host#http://}" appointment
  echo "$slug: $name 201"
}
register acme "$ACME" doctor1 "Acme Doctor"
register hosp "$HOSP" doctor1 "Hosp Doctor"
register beta "$APP" beta-doctor1 "Beta Doctor"
# sees SLUG HOST USER NAME [CURL ARGS...]: the tenant's patient lists exactly NAME.
sees() {
  local slug=$1 host=$2 user=$3 name=$4 t; shift 4
  t=$(token "$slug" "$user")
  status=$(call GET "$host$APPT/patient/doctors" -H "Authorization: Bearer $t" "$@")
  expect 200 "GET /patient/doctors as $user of $slug" appointment
  [ "$(doctor_names)" = "$name" ] || fail "$user of $slug sees [$(doctor_names)], not [$name]" appointment
  echo "$user of $slug sees [$name]"
}
sees acme "$ACME" patient1 "Acme Doctor"
sees hosp "$HOSP" patient1 "Hosp Doctor"
sees beta "$APP" beta-patient1 "Beta Doctor"
count=$(psql_in postgres appointment 'select count(*) from t_acme.doctor')
[ "$count" = 1 ] || fail "t_acme.doctor holds $count rows, not 1" postgres
echo "t_acme.doctor: 1 row"

step "4. the caller's tenant header is ignored: X-Tenant: beta and baggage tenantId=beta"
sees acme "$ACME" patient1 "Acme Doctor" -H 'X-Tenant: beta' -H 'baggage: tenantId=beta'

step "5. mismatch: an acme token on hosp is 401; an organization token on the api-client group 403; unknown host 404"
ACME_TOKEN=$(token acme patient1)
BETA_TOKEN=$(token beta beta-patient1)
status=$(call GET "$HOSP$APPT/patient/doctors" -H "Authorization: Bearer $ACME_TOKEN")
expect_code 401 AUTH_REQUIRED "an acme token on hosp.localhost"
status=$(call GET "$APIH$APPT/doctor/me" -H "Authorization: Bearer $BETA_TOKEN")
expect_code 403 TENANT_MODE_MISMATCH "a beta-patient1 token on api.localhost"
status=$(call GET "http://nope.localhost:$GATEWAY_PORT$APPT/patient/doctors" \
  --resolve "nope.localhost:$GATEWAY_PORT:127.0.0.1" -H "Authorization: Bearer $ACME_TOKEN")
expect 404 "an unknown host"
echo "401 AUTH_REQUIRED, 403 TENANT_MODE_MISMATCH, 404"

step "6. api-client: api-partner's client token on api.localhost, X-Subject-Ref names the doctor"
kcadm() { compose exec -T keycloak /opt/keycloak/bin/kcadm.sh "$@" --config /tmp/smoke-kcadm.config; }
kcadm config credentials --server http://localhost:8080 --realm master --user admin --password admin >/dev/null \
  || fail "kcadm could not sign in" keycloak
PARTNER_SECRET=$(kcadm get clients -r demo -q clientId=api-partner --fields secret --format csv --noquotes 2>/dev/null | tr -d '\r\n')
[ -n "$PARTNER_SECRET" ] || fail "no secret for api-partner in realm demo" keycloak
partner_token() {
  printf 'data-urlencode = "grant_type=client_credentials"\ndata-urlencode = "client_id=api-partner"\ndata-urlencode = "client_secret=%s"\n' \
    "$PARTNER_SECRET" | curl -s --resolve "$DEMO_TOKEN_RESOLVE" -X POST "$AUTH/realms/demo/protocol/openid-connect/token" -K - \
    | python3 -c 'import json,sys; print(json.load(sys.stdin)["access_token"])' 2>/dev/null || true
}
PT=$(partner_token)
[ -n "$PT" ] || fail "no client-credentials token for api-partner" keycloak
status=$(call POST "$APIH$APPT/doctor/me" -H "Authorization: Bearer $PT" -H 'X-Subject-Ref: dr-001' \
  -H 'Content-Type: application/json' -d '{"fullName":"Partner Doctor One","specialty":"Cardiology"}')
expect 201 "POST /doctor/me as api-partner for dr-001" appointment
# The registration's trace: the service logs the change inside the request, with the caller, on either stack (as
# tests/gateway/up.sh traces its update); the access lines of the servlet stack carry no caller.
PARTNER_TRACE=$(header Trace-Id)
[ -n "$PARTNER_TRACE" ] || fail "no Trace-Id on the POST"
status=$(call GET "$APIH$APPT/doctor/me" -H "Authorization: Bearer $PT" -H 'X-Subject-Ref: dr-001')
expect 200 "GET /doctor/me as api-partner for dr-001" appointment
[ "$(data_field fullName)" = "Partner Doctor One" ] || fail "dr-001's profile is named $(data_field fullName)"
status=$(call GET "$APIH$APPT/doctor/me" -H "Authorization: Bearer $PT" -H 'X-Subject-Ref: dr-002')
expect 404 "GET /doctor/me as api-partner for dr-002" appointment
status=$(call GET "$APIH$APPT/doctor/me" -H 'X-Subject-Ref: dr-001')
expect 401 "GET /doctor/me on api.localhost without a token"
found=""
for _ in $(seq 1 15); do
  logs=$(compose logs --no-color appointment 2>/dev/null || true)
  if awk -v trace="$PARTNER_TRACE" -v user='"userId":"ref:dr-001"' \
      'index($0, trace) && index($0, user) { hit = 1 } END { exit !hit }' <<<"$logs"; then
    found=yes; break
  fi
  sleep 1
done
[ -n "$found" ] || fail "Trace-Id $PARTNER_TRACE with userId ref:dr-001 not in appointment's log" appointment
echo "201, 200 Partner Doctor One, 404, 401; appointment logged userId ref:dr-001 on Trace-Id $PARTNER_TRACE"

step "7. per-tenant rate: 30 parallel partner calls meet partner's limit (5/s); an acme call meanwhile is 200"
PT=$(partner_token)
[ -n "$PT" ] || fail "no client-credentials token for api-partner" keycloak
ACME_TOKEN=$(token acme patient1)
mkdir -p "$WORK/burst"
# Each call gives up after 20 s (000, never counted as a 429), so one lost connection cannot stall the smoke.
burst() {
  seq -w 1 30 | PT=$PT WORK=$WORK APIH=$APIH APPT=$APPT RES="api.localhost:$GATEWAY_PORT:127.0.0.1" \
    xargs -P 30 -I{} sh -c 'printf "header = \"Authorization: Bearer %s\"\n" "$PT" | curl -s --max-time 20 -K - --resolve "$RES" \
      -o "$WORK/burst/{}.body" -w "%{http_code}\n" -H "X-Subject-Ref: burst-{}" "$APIH$APPT/doctor/me" > "$WORK/burst/{}.status"'
}
burst &
BURST=$!
status=$(call GET "$ACME$APPT/patient/doctors" -H "Authorization: Bearer $ACME_TOKEN")
wait "$BURST" || true
expect 200 "an acme call during partner's burst" appointment
limited=0
for f in "$WORK"/burst/*.status; do
  n=${f%.status}
  if [ "$(cat "$f")" = 429 ] && grep -q '"code":"RATE_LIMITED"' "$n.body"; then limited=$((limited + 1)); fi
done
[ "$limited" -ge 1 ] || fail "no 429 RATE_LIMITED among 30 parallel partner calls: $(cat "$WORK"/burst/*.status | sort | uniq -c | tr '\n' ' ')"
echo "$limited of 30 partner calls 429 RATE_LIMITED ($(cat "$WORK"/burst/*.status | sort | uniq -c | tr -s ' ' | tr '\n' ';')); acme 200"

step "8. realm sign-in from the host: acme.localhost goes to realm t-acme; patient1 signs in; SESSION, XSRF-TOKEN"
status=$(call GET "$ACME/oauth2/authorization/keycloak")
case $(header Location) in */realms/t-acme/*) ;; *) fail "the sign-in start on acme.localhost answered $status to $(header Location)" ;; esac
echo "Location $(header Location)"
JAR=$WORK/acme.jar
page=$(curl -sS -L "${R[@]}" -c "$JAR" -b "$JAR" -D "$WORK/kc-headers" "$ACME/oauth2/authorization/keycloak") \
  || fail "the sign-in start did not answer"
DEMO_KC_COOKIE_HOST=auth.localhost demo_kc_cookies "$WORK/kc-headers" "$JAR"
action=$(printf '%s' "$page" | demo_form_action)
case $action in "$AUTH"/realms/t-acme/login-actions/*) ;; *) fail "no t-acme login form on the auth host (action: ${action:-none})" keycloak gateway ;; esac
callback=$(printf '%s' "$DEMO_USER_PASSWORD" | curl -sS "${R[@]}" -c "$JAR" -b "$JAR" -o /dev/null -w '%{redirect_url}' \
  --data-urlencode username=patient1 --data-urlencode "password@-" --data-urlencode "credentialId=" "$action")
case $callback in "$ACME"/login/oauth2/code/tenant-acme\?*) ;; *) fail "the login form did not lead to acme's callback: ${callback:-none}" keycloak ;; esac
status=$(curl -sS "${R[@]}" -c "$JAR" -b "$JAR" -o "$WORK/body" -w '%{http_code}' "$callback")
case $status in 302 | 303) ;; *) fail "the callback answered $status: $(head -c 300 "$WORK/body")" ;; esac
awk -F'\t' '$1 ~ /acme\.localhost$/ && $6 == "SESSION" { hit = 1 } END { exit !hit }' "$JAR" \
  || fail "no SESSION cookie for acme.localhost after the callback"
status=$(call GET "$ACME$APPT/patient/doctors" -b "$JAR" -c "$JAR")
expect 200 "GET /patient/doctors with acme's session" appointment
[ "$(doctor_names)" = "Acme Doctor" ] || fail "acme's session sees [$(doctor_names)], not [Acme Doctor]"
awk -F'\t' '$1 ~ /acme\.localhost$/ && $6 == "XSRF-TOKEN" { hit = 1 } END { exit !hit }' "$JAR" \
  || fail "no XSRF-TOKEN cookie for acme.localhost"
echo "SESSION and XSRF-TOKEN for acme.localhost; GET 200 [Acme Doctor]"

step "9. suspension: hosp suspended at the registry; within 30 s hosp is 403 TENANT_SUSPENDED, acme still 200"
registry_suspend hosp "tenancy smoke" || fail "registry_suspend hosp" tenant-registry
HOSP_TOKEN=$(token hosp patient1)
until_status 30 403 TENANT_SUSPENDED "hosp" "$HOSP$APPT/patient/doctors" -H "Authorization: Bearer $HOSP_TOKEN"
ACME_TOKEN=$(token acme patient1)
status=$(call GET "$ACME$APPT/patient/doctors" -H "Authorization: Bearer $ACME_TOKEN")
expect 200 "an acme call with hosp suspended" appointment
echo "acme 200"

step "10. activity: a record on gateway.activity.v1 with the header tenant-id:acme and \"tenantId\":\"acme\""
records=""
# awk reads every record: a grep -q that exits early would SIGPIPE the writer, which pipefail reports.
acme_record() { awk 'index($0, "tenant-id:acme") && index($0, "\"tenantId\":\"acme\"") { hit = 1 } END { exit !hit }' <<<"$records"; }
for _ in $(seq 1 3); do
  records=$(compose exec -T kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server kafka:9092 \
    --topic gateway.activity.v1 --from-beginning --property print.headers=true --timeout-ms 10000 2>/dev/null || true)
  acme_record && break
  sleep 2
done
acme_record \
  || fail "no activity record with tenant-id:acme and \"tenantId\":\"acme\" (records: $(printf '%s\n' "$records" | grep -c .))"
echo "$(printf '%s\n' "$records" | grep -c 'tenant-id:acme') records of acme among $(printf '%s\n' "$records" | grep -c .)"

step "11. offboarding: beta offboarded; 403 TENANT_SUSPENDED, then removed, then 401; schemas and roles gone"
BETA_TOKEN=$(token beta beta-patient1)
registry_offboard beta || fail "registry_offboard beta" tenant-registry
until_status 30 403 TENANT_SUSPENDED "beta" "$APP$APPT/patient/doctors" -H "Authorization: Bearer $BETA_TOKEN"
from=$(now_ms) state=""
while :; do
  state=$(registry_status beta || true)
  [ "$state" = removed ] && { echo "beta removed after $(( $(now_ms) - from )) ms"; break; }
  [ $(( $(now_ms) - from )) -lt 120000 ] || {
    registry_get beta >&2 || true
    fail "beta is ${state:-unknown}, not removed, 120 s after the offboard" tenant-registry
  }
  disk_ok
  sleep 2
done
# A fresh token when Keycloak still issues one for beta's organization; else the one held since the offboard.
BETA_HELD=$BETA_TOKEN
BETA_TOKEN=$(tenant_token beta beta-patient1 2>/dev/null || true)
[ -n "$BETA_TOKEN" ] || BETA_TOKEN=$BETA_HELD
status=$(call GET "$APP$APPT/patient/doctors" -H "Authorization: Bearer $BETA_TOKEN")
expect_code 401 AUTH_REQUIRED "a beta token once beta is removed"
echo "a beta token: 401 AUTH_REQUIRED"
for where in "postgres appointment" "reporting-postgres reporting"; do
  set -- $where
  schemas=$(tenant_schemas "$1" "$2")
  case " $schemas " in *" t_beta "*) fail "$1 ($2) still holds t_beta: [$schemas]" "$1" ;; esac
  roles=$(psql_in "$1" "$2" "select count(*) from pg_roles where rolname like 't\_beta\_\_%'")
  [ "$roles" = 0 ] || fail "$1 still has $roles roles t_beta__*" "$1"
  echo "$1/$2: [$schemas], no t_beta__ role"
done

echo "SMOKE OK"
