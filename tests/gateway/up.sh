#!/usr/bin/env bash
# The gateway's --up smoke (P49, scripts/build-gateway.sh --up): a demo's whole platform from its one
# docker-compose.yml (gateway, Keycloak with the overlay and seed one-shots, Redis, the two services, Kafka, the
# flags server, the audit service and its console, the telemetry stack), driven end to end through the gateway as
# a browser and a mobile app would: no token and the auth host's allowlist, the bearer path (aud names the system
# and the gateway), a booking with an Idempotency-Key, the web sign-in through Keycloak's own form with the
# session and CSRF cookies, the trace id in the response and in the service's log, a session ended in Keycloak,
# a route flag switched off and on in the flags console, the activity record, the audit console (the booking's
# CREATED row and the gateway's activity row), the event in reporting, the trace in the telemetry backend, Redis
# down and the breaker.
#
# Usage: bash tests/gateway/up.sh <demo dir>      (demo or demo-servlet)
# Compose project elioo-gw-smoke-<demo>; every host port is moved off the demo's defaults (GATEWAY_PORT=58080,
# GATEWAY_MANAGEMENT_PORT=58081, ...), so a demo can run beside it. Every call to the gateway goes to
# app.localhost or auth.localhost with curl --resolve to 127.0.0.1.
# Images: scripts/build-demo-images.sh builds them first under elioo-gw-smoke-* tags, removed again at the end
# (SMOKE_KEEP_IMAGES=1 keeps them; SMOKE_IMAGES_PREBUILT=1 skips the build and runs the tags in the environment,
# or the demo's own). Pulled base images are never removed. The stack and its volumes are removed on exit.
# Each step prints "== <step>"; a failure prints "FAIL: <reason>" and the last 80 lines of the service's log.
set -euo pipefail
[ $# -eq 1 ] && [ -f "$1/docker-compose.yml" ] || { echo "usage: $0 <demo dir (demo or demo-servlet)>" >&2; exit 2; }
HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/../.." && pwd)
cd "$1"
DEMO=$(basename "$PWD")
PROJECT=elioo-gw-smoke-$DEMO

export GATEWAY_PORT=${GATEWAY_PORT:-58080} GATEWAY_MANAGEMENT_PORT=${GATEWAY_MANAGEMENT_PORT:-58081} \
  KEYCLOAK_PORT=${KEYCLOAK_PORT:-58280} POSTGRES_PORT=${POSTGRES_PORT:-56433} \
  REPORTING_POSTGRES_PORT=${REPORTING_POSTGRES_PORT:-56434} KAFKA_PORT=${KAFKA_PORT:-59294} \
  KAFKA_UI_PORT=${KAFKA_UI_PORT:-58285} FLAGS_PORT=${FLAGS_PORT:-58291} FLAGS_DB_PORT=${FLAGS_DB_PORT:-56435} \
  AUDIT_PORT=${AUDIT_PORT:-58290} AUDIT_POSTGRES_PORT=${AUDIT_POSTGRES_PORT:-56436} \
  OTLP_GRPC_PORT=${OTLP_GRPC_PORT:-54317} OTLP_HTTP_PORT=${OTLP_HTTP_PORT:-54318} GRAFANA_PORT=${GRAFANA_PORT:-53000} \
  TEMPO_PORT=${TEMPO_PORT:-53200} PROMETHEUS_PORT=${PROMETHEUS_PORT:-59090}
export DEMO_USER_PASSWORD=${DEMO_USER_PASSWORD:-Demo-Local-Pass-1}
if [ "${SMOKE_IMAGES_PREBUILT:-0}" != 1 ]; then
  export GATEWAY_IMAGE=elioo-gw-smoke-gateway:$DEMO FLAGS_SERVER_IMAGE=elioo-gw-smoke-flags-server:$DEMO \
    AUDIT_IMAGE=elioo-gw-smoke-audit:$DEMO IMAGE=elioo-gw-smoke-appointment:$DEMO \
    REPORTING_IMAGE=elioo-gw-smoke-reporting:$DEMO KEYCLOAK_OVERLAY_IMAGE=elioo-gw-smoke-keycloak-overlay:$DEMO \
    TENANT_REGISTRY_IMAGE=elioo-gw-smoke-tenant-registry:$DEMO \
    ANALYTICS_IMAGE=elioo-gw-smoke-analytics:$DEMO CONNECT_IMAGE=elioo-gw-smoke-kafka-connect:$DEMO
fi

APP=http://app.localhost:$GATEWAY_PORT
AUTH=http://auth.localhost:$GATEWAY_PORT
API=$APP/api/v1/appointment
REPORTS=$APP/api/v1/reporting
FLAGS=http://localhost:$FLAGS_PORT
CONSOLE=http://localhost:$AUDIT_PORT
R=(--resolve "app.localhost:$GATEWAY_PORT:127.0.0.1" --resolve "auth.localhost:$GATEWAY_PORT:127.0.0.1")
FLAG=route.GET./api/v1/appointment/patient/me
WORK=$(mktemp -d)

compose() { docker compose -p "$PROJECT" "$@"; }
cleanup() {
  # SMOKE_KEEP_STACK=1 leaves the stack up to look into a failure (docker compose -p <project> down -v after).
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

free_kb=$(df -Pk . | awk 'NR == 2 { print $4 }')
[ "$free_kb" -ge $((5 * 1024 * 1024)) ] || { echo "FAIL: under 5 GB free ($((free_kb / 1024)) MB)"; exit 1; }

# shellcheck source=tests/lib/demo-auth.sh
. "$REPO/tests/lib/demo-auth.sh"
# Tokens through the gateway's auth host, as a mobile app gets them.
export DEMO_TOKEN_URL=$AUTH/realms/demo/protocol/openid-connect/token
export DEMO_TOKEN_RESOLVE=auth.localhost:$GATEWAY_PORT:127.0.0.1

# call METHOD URL [CURL ARGS...]: prints the status (000: no answer); the body in $WORK/body, the headers in
# $WORK/headers.
call() {
  local method=$1 url=$2; shift 2
  : > "$WORK/body"; : > "$WORK/headers"
  curl -s "${R[@]}" -X "$method" -o "$WORK/body" -D "$WORK/headers" -w '%{http_code}' "$url" "$@" || true
}
header() { { grep -i "^$1:" "$WORK/headers" || true; } | head -1 | cut -d: -f2- | tr -d '\r' | sed 's/^ *//'; }
# The envelope's error code (the first "code" in the body), empty when there is none.
code_of() { grep -o '"code":"[A-Za-z0-9_]*"' "$WORK/body" 2>/dev/null | head -1 | cut -d'"' -f4 || true; }
data_field() { python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["data"][sys.argv[2]])' "$WORK/body" "$1"; }
bearer() { echo "Authorization: Bearer $(demo_token "$1")"; }
# expect WANT WHAT [SERVICE...]: the last call's status must be WANT.
expect() { [ "$status" = "$1" ] || fail "$2 answered $status: $(head -c 400 "$WORK/body")" "${@:3}"; }
# A JWT's payload claim, read without checking the signature (the gateway and the service check it).
claim() {
  printf '%s' "$1" | cut -d. -f2 | python3 -c '
import base64, json, sys
s = sys.stdin.read().strip(); s += "=" * (-len(s) % 4)
v = json.loads(base64.urlsafe_b64decode(s)).get(sys.argv[1])
print(json.dumps(v) if isinstance(v, (list, dict)) else v)' "$2"
}
wait_exit0() {  # $1 the one-shot service, $2 seconds
  local state="" _
  for _ in $(seq 1 "$2"); do
    state=$(compose ps -a --format '{{.State}} {{.ExitCode}}' "$1" 2>/dev/null || true)
    case $state in "exited 0") echo "$1 exited 0"; return ;; exited*) fail "$1 exited: $state" "$1" ;; esac
    sleep 1
  done
  fail "$1 did not finish in $2 s ($state)" "$1"
}
wait_up() {  # $1 URL, $2 seconds, $3 service (for the log)
  local health="" _
  for _ in $(seq 1 "$2"); do
    health=$(curl -s "$1" || true)
    if python3 -c 'import json,sys; sys.exit(0 if json.loads(sys.argv[1]).get("status") == "UP" else 1)' "$health" 2>/dev/null; then
      echo "$3 UP"; return
    fi
    sleep 1
  done
  fail "$3 never UP at $1: ${health:-no answer}" "$3"
}
# The kcadm session of the steps that act as Keycloak's admin (the throwaway master admin of the local compose).
kcadm() { compose exec -T keycloak /opt/keycloak/bin/kcadm.sh "$@" --config /tmp/smoke-kcadm.config; }
# Every table row of a page, one line each, its cells joined by " | ".
rows() {
  python3 -c '
import sys
from html.parser import HTMLParser
class Rows(HTMLParser):
    def __init__(self):
        super().__init__(); self.rows = []; self.cells = []
    def handle_starttag(self, tag, attrs):
        if tag == "tr": self.rows.append([])
        elif tag in ("td", "th"): self.cells.append([])
    def handle_endtag(self, tag):
        if tag in ("td", "th") and self.cells and self.rows:
            self.rows[-1].append(" ".join("".join(self.cells.pop()).split()))
        elif tag == "tr" and self.rows:
            row = self.rows.pop()
            if any(row): print(" | ".join(row))
    def handle_data(self, data):
        if self.cells: self.cells[-1].append(data)
Rows().feed(sys.stdin.read())'
}
# The password of a demo user posted to a login form: on stdin, never a command line. $1 action, $2 user, $3 jar;
# extra curl arguments follow.
post_login() {
  local action=$1 user=$2 jar=$3; shift 3
  printf '%s' "$DEMO_USER_PASSWORD" | curl -sS "${R[@]}" -c "$jar" -b "$jar" "$@" \
    --data-urlencode "username=$user" --data-urlencode "password@-" --data-urlencode "credentialId=" "$action"
}

step "1. startup: images, compose up, the overlay and seed one-shots exit 0, the gateway ready"
if [ "${SMOKE_IMAGES_PREBUILT:-0}" != 1 ]; then
  bash "$REPO/scripts/build-demo-images.sh" "$PWD" || fail "scripts/build-demo-images.sh failed"
fi
compose down -v --remove-orphans >/dev/null 2>&1 || true
compose up -d --no-build >"$WORK/up.log" 2>&1 || { cat "$WORK/up.log" >&2; fail "compose up failed" gateway seed overlay; }
wait_exit0 overlay 240
wait_exit0 seed 120
wait_up "http://localhost:$GATEWAY_MANAGEMENT_PORT/actuator/health/readiness" 180 gateway
wait_up "$FLAGS/actuator/health" 180 flags-server
wait_up "$CONSOLE/actuator/health/readiness" 180 audit

step "2. no token: 401 AUTH_REQUIRED, with Trace-Id and X-Content-Type-Options"
status=$(call GET "$API/patient/me")
expect 401 "GET /patient/me without a token"
[ "$(code_of)" = AUTH_REQUIRED ] || fail "no token answered code $(code_of)"
[ -n "$(header Trace-Id)" ] || fail "no Trace-Id on the 401"
[ "$(header X-Content-Type-Options)" = nosniff ] || fail "no X-Content-Type-Options: nosniff on the 401"
echo "401 AUTH_REQUIRED, Trace-Id $(header Trace-Id)"

step "3. auth host: the admin console and introspection are 404"
status=$(call GET "$AUTH/admin/master/console/")
expect 404 "the admin console on the auth host"
status=$(call POST "$AUTH/realms/demo/protocol/openid-connect/token/introspect" -d token=x)
expect 404 "introspection on the auth host"
echo "404, 404"

step "4. bearer: a token from the conformance client through the auth host; registrations, a booking"
demo_token_init || fail "could not read the conformance client's secret with kcadm.sh" keycloak
token=$(demo_token patient1)
[ -n "$token" ] || fail "no token for patient1 through the auth host: $(demo_token_answer patient1 | head -c 300)"
aud=$(claim "$token" aud)
case $aud in *'"demo-api"'*) ;; *) fail "the token's aud lacks demo-api: $aud" ;; esac
case $aud in *'"demo-gateway"'*) ;; *) fail "the token's aud lacks demo-gateway: $aud" ;; esac
PATIENT_SUB=$(claim "$token" sub)
echo "aud $aud; patient1 sub $PATIENT_SUB"
# The services may still be starting: the first call is retried while the gateway answers 502 or 503.
for _ in $(seq 1 90); do
  status=$(call POST "$API/doctor/me" -H "$(bearer doctor1)" -H 'Content-Type: application/json' \
    -d '{ "fullName": "Dr. Gateway Smoke", "specialty": "Cardiology" }')
  case $status in 502 | 503 | 504) sleep 2 ;; *) break ;; esac
done
expect 201 "POST /doctor/me" appointment
DOCTOR_ID=$(data_field id)
status=$(call POST "$API/patient/me" -H "Authorization: Bearer $token" -H 'Content-Type: application/json' \
  -d '{"fullName":"Smoke Patient","dateOfBirth":"1990-04-12"}')
expect 201 "POST /patient/me" appointment
PATIENT_ID=$(data_field id)
status=$(call GET "$API/patient/me" -H "Authorization: Bearer $token")
expect 200 "GET /patient/me with the bearer token" appointment
DAY=$(python3 -c 'import datetime; print(datetime.datetime.now(datetime.timezone.utc).date() + datetime.timedelta(days=1))')
KEY=$(uuidgen)
book() {
  call POST "$API/patient/appointments" -H "$(bearer patient1)" -H 'Content-Type: application/json' \
    -H "Idempotency-Key: $KEY" -d "{ \"doctorId\": \"$DOCTOR_ID\", \"startsAt\": \"${DAY}T10:00:00Z\", \"reason\": \"Gateway smoke\" }"
}
status=$(book)
expect 201 "the booking" appointment
APPOINTMENT_ID=$(data_field id)
status=$(book)
expect 201 "the booking again with the same Idempotency-Key" appointment
[ "$(data_field id)" = "$APPOINTMENT_ID" ] || fail "the retried booking made another appointment: $(data_field id)"
echo "doctor $DOCTOR_ID, patient $PATIENT_ID, appointment $APPOINTMENT_ID (the retry replayed it)"

step "5. web sign-in: Keycloak's form through the gateway; SESSION and XSRF-TOKEN; CSRF on PUT"
JAR=$WORK/web.jar
page=$(curl -sS -L "${R[@]}" -c "$JAR" -b "$JAR" -D "$WORK/kc-headers" "$APP/oauth2/authorization/keycloak") \
  || fail "the sign-in start did not answer"
demo_kc_cookies "$WORK/kc-headers" "$JAR"
action=$(printf '%s' "$page" | demo_form_action)
case $action in "$AUTH"/realms/demo/login-actions/*) ;; *) fail "no Keycloak login form on the auth host (action: ${action:-none})" keycloak gateway ;; esac
# Keycloak answers the form with a redirect to the gateway's callback; that one is followed, its redirect is not.
callback=$(post_login "$action" patient1 "$JAR" -o /dev/null -w '%{redirect_url}')
case $callback in "$APP"/login/oauth2/code/keycloak\?*) ;; *) fail "the login form did not lead to the callback: ${callback:-none}" keycloak ;; esac
status=$(curl -sS "${R[@]}" -c "$JAR" -b "$JAR" -o "$WORK/body" -w '%{http_code}' "$callback")
case $status in 302 | 303) ;; *) fail "the callback answered $status: $(head -c 300 "$WORK/body")" ;; esac
grep -q $'\tSESSION\t' "$JAR" || fail "no SESSION cookie after the callback"
status=$(call GET "$API/patient/me" -b "$JAR" -c "$JAR")
expect 200 "GET /patient/me with the session" appointment
grep -q $'\tXSRF-TOKEN\t' "$JAR" || fail "no XSRF-TOKEN cookie"
xsrf=$(awk -F'\t' '$6 == "XSRF-TOKEN" { print $7 }' "$JAR" | tail -1)
body='{"fullName":"Smoke Patient","dateOfBirth":"1990-04-12"}'
status=$(call PUT "$API/patient/me" -b "$JAR" -c "$JAR" -H 'Content-Type: application/json' -d "$body")
expect 403 "PUT /patient/me without X-XSRF-TOKEN"
status=$(call PUT "$API/patient/me" -b "$JAR" -c "$JAR" -H 'Content-Type: application/json' -H "X-XSRF-TOKEN: $xsrf" -d "$body")
expect 200 "PUT /patient/me with X-XSRF-TOKEN" appointment
# The update's trace: the service logs the change inside the request (with the caller), on either stack.
WEB_TRACE=$(header Trace-Id)
echo "SESSION and XSRF-TOKEN set; GET 200; PUT 403 without the token, 200 with it; Trace-Id $WEB_TRACE"

step "6. trace: the web update's Trace-Id is in appointment's log, on a line with userId $PATIENT_SUB"
found=""
for _ in $(seq 1 15); do
  # Captured first, and awk reads it all: a grep -q that exits early would SIGPIPE the writer, which pipefail reports.
  logs=$(compose logs --no-color appointment 2>/dev/null || true)
  if awk -v trace="$WEB_TRACE" -v user="\"userId\":\"$PATIENT_SUB\"" \
      'index($0, trace) && index($0, user) { hit = 1 } END { exit !hit }' <<<"$logs"; then
    found=yes; break
  fi
  sleep 1
done
[ -n "$found" ] || fail "Trace-Id $WEB_TRACE with userId $PATIENT_SUB not in appointment's log" appointment
echo "found"

step "7. the user's sessions ended in Keycloak: the session and the bearer token are 401"
old_token=$(demo_token patient1)
kcadm config credentials --server http://localhost:8080 --realm master --user admin --password admin >/dev/null \
  || fail "kcadm could not sign in" keycloak
kcadm create "users/$PATIENT_SUB/logout" -r demo >/dev/null 2>&1 || fail "kcadm could not end patient1's sessions" keycloak
status=$(call GET "$API/patient/me" -b "$JAR" -c "$JAR")
expect 401 "the session call after the logout"
status=$(call GET "$API/patient/me" -H "Authorization: Bearer $old_token")
expect 401 "the bearer call after the logout"
echo "401, 401"

step "8. flags: the console (first sign-in changes the password) switches $FLAG off, then on"
READ_TOKEN=local-read-token-0123456789-abcdefghijkl
registered=""
for _ in $(seq 1 30); do
  if curl -s -H "Authorization: Bearer $READ_TOKEN" "$FLAGS/ff4j/store/groups/appointment" \
      | python3 -c 'import json,sys; sys.exit(0 if any(f["uid"] == sys.argv[1] for f in json.load(sys.stdin)) else 1)' "$FLAG" 2>/dev/null; then
    registered=yes; break
  fi
  sleep 1
done
[ -n "$registered" ] || fail "$FLAG not registered with the flags server" appointment flags-server
FJAR=$WORK/flags.jar
csrf_of() { sed -nE 's/.*name="_csrf"[[:space:]]+value="([^"]+)".*/\1/p' | head -1; }
csrf=$( (curl -s -c "$FJAR" "$FLAGS/login" || true) | csrf_of)
[ -n "$csrf" ] || fail "no CSRF token on the flags console's /login" flags-server
curl -s -o /dev/null -b "$FJAR" -c "$FJAR" "$FLAGS/login" --data-urlencode username=admin \
  --data-urlencode password=Temporary-Pass-1 --data-urlencode "_csrf=$csrf"
csrf=$( (curl -s -b "$FJAR" -c "$FJAR" "$FLAGS/account/password" || true) | csrf_of)
[ -n "$csrf" ] || fail "no CSRF token on the forced password change" flags-server
code=$(curl -s -o /dev/null -w '%{http_code}' -b "$FJAR" -c "$FJAR" "$FLAGS/account/password" \
  --data-urlencode current=Temporary-Pass-1 --data-urlencode password=Gateway-Smoke-Pass-2 \
  --data-urlencode confirm=Gateway-Smoke-Pass-2 --data-urlencode "_csrf=$csrf")
case $code in 2?? | 3??) ;; *) fail "the forced password change answered $code" flags-server ;; esac
toggle() {
  curl -s -o /dev/null -w '%{http_code}' -b "$FJAR" -c "$FJAR" -G "$FLAGS/ff4j-console/features" \
    --data-urlencode "op=$1" --data-urlencode "uid=$FLAG" -H "Origin: $FLAGS"
}
# until WANT [CODE]: within 30 s a fresh bearer GET /patient/me answers WANT (with the envelope's CODE).
until_route() {
  local from; from=$(now_ms)
  while :; do
    status=$(call GET "$API/patient/me" -H "$(bearer patient1)")
    if [ "$status" = "$1" ] && { [ -z "${2:-}" ] || [ "$(code_of)" = "$2" ]; }; then
      echo "$1${2:+ $2} after $(( $(now_ms) - from )) ms"; return
    fi
    [ $(( $(now_ms) - from )) -lt 30000 ] || fail "the route answered $status, not $1 ${2:-}, 30 s after the switch: $(head -c 300 "$WORK/body")" appointment
    sleep 1
  done
}
code=$(toggle disable)
case $code in 2?? | 3??) ;; *) fail "the console's disable answered $code" flags-server ;; esac
until_route 503 FEATURE_DISABLED
code=$(toggle enable)
case $code in 2?? | 3??) ;; *) fail "the console's enable answered $code" flags-server ;; esac
until_route 200
curl -s -b "$FJAR" "$FLAGS/audit" | rows > "$WORK/flag-audit.txt"
grep -q -- "$FLAG" "$WORK/flag-audit.txt" || { cat "$WORK/flag-audit.txt" >&2; fail "the flags console's audit page does not show $FLAG" flags-server; }
echo "the flags console's audit page shows the switches of $FLAG"

step "9. activity: a 404 with an id in its path is recorded masked on gateway.activity.v1"
RANDOM_ID=$(uuidgen | tr '[:upper:]' '[:lower:]')
status=$(call GET "$API/patient/appointments/$RANDOM_ID" -H "$(bearer patient1)")
expect 404 "GET /patient/appointments/<random id>" appointment
masked='"route":"/api/v1/appointment/patient/appointments/{id}"'
records=""
for _ in $(seq 1 3); do
  records=$(compose exec -T kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server kafka:9092 \
    --topic gateway.activity.v1 --from-beginning --timeout-ms 10000 2>/dev/null || true)
  printf '%s\n' "$records" | grep -F "$masked" | grep -q '"status":404' && break
  sleep 2
done
printf '%s\n' "$records" | grep -F "$masked" | grep -q '"status":404' || fail "no activity record with $masked and status 404 (records: $(printf '%s\n' "$records" | wc -l))"
if printf '%s' "$records" | grep -q "$RANDOM_ID"; then fail "an activity record holds the raw id $RANDOM_ID"; fi
echo "$(printf '%s\n' "$records" | grep -c .) records; the masked route is there, the id is not"

step "10. the audit console (auditor1, through Keycloak's form on the auth host): the booking and the activity"
AJAR=$WORK/audit.jar
page=$(curl -sS -L "${R[@]}" -c "$AJAR" -b "$AJAR" -D "$WORK/kc-headers" "$CONSOLE/audit") \
  || fail "the audit console did not lead to Keycloak" audit
demo_kc_cookies "$WORK/kc-headers" "$AJAR"
action=$(printf '%s' "$page" | demo_form_action)
case $action in "$AUTH"/realms/demo/login-actions/*) ;; *) fail "no Keycloak login form for the console (action: ${action:-none})" audit keycloak ;; esac
landed=$(post_login "$action" auditor1 "$AJAR" -L -o "$WORK/landing.html" -w '%{http_code}')
[ "$landed" = 200 ] && grep -q 'Audit trail' "$WORK/landing.html" \
  || { head -c 600 "$WORK/landing.html" >&2; fail "auditor1 landed on $landed, not the audit tab" audit; }
# search_until PATH LABEL PATTERN...: GETs the page until a row matches each grep -E pattern, within 20 s.
search_until() {
  local path=$1 label=$2 from missing p; shift 2
  from=$(now_ms)
  while :; do
    curl -sS -b "$AJAR" -c "$AJAR" "$CONSOLE$path" | rows > "$WORK/rows.txt" || true
    missing=""
    for p in "$@"; do grep -Eq -- "$p" "$WORK/rows.txt" || missing="$missing [$p]"; done
    [ -z "$missing" ] && { echo "$label: found after $(( $(now_ms) - from )) ms"; return; }
    [ $(( $(now_ms) - from )) -lt 20000 ] || { cat "$WORK/rows.txt" >&2; fail "$label lacks$missing after 20 s" audit; }
    sleep 1
  done
}
search_until "/audit?subjectId=$PATIENT_ID" "the booking's trail" "\| CREATED \| .*appointment $APPOINTMENT_ID"
search_until "/activity?userId=$PATIENT_SUB" "patient1's activity" \
  "\| $PATIENT_SUB \| [^|]+ \| GET \| /api/v1/appointment/patient/appointments/\{id\} \| 404 \|"

step "11. reporting: the booking reached reporting's copy (admin1, through the gateway)"
from=$(now_ms)
while :; do
  status=$(call GET "$REPORTS/admin/appointments/daily-counts?from=$DAY&to=$DAY" -H "$(bearer admin1)")
  count=$(python3 -c '
import json, sys
try:
    rows = json.load(open(sys.argv[1]))["data"]
    print(sum(r["count"] for r in rows if r["doctorId"] == sys.argv[2]))
except Exception:
    print(0)' "$WORK/body" "$DOCTOR_ID")
  [ "$status" = 200 ] && [ "$count" = 1 ] && { echo "daily count 1 after $(( $(now_ms) - from )) ms"; break; }
  [ $(( $(now_ms) - from )) -lt 30000 ] || fail "reporting answered $status, count ${count:-none}: $(head -c 300 "$WORK/body")" reporting
  sleep 1
done

step "12. telemetry: the web update's trace is in the backend (Tempo)"
from=$(now_ms)
while :; do
  code=$(curl -s -o /dev/null -w '%{http_code}' "http://localhost:$TEMPO_PORT/api/traces/$WEB_TRACE" || true)
  [ "$code" = 200 ] && { echo "trace $WEB_TRACE found after $(( $(now_ms) - from )) ms"; break; }
  [ $(( $(now_ms) - from )) -lt 90000 ] || fail "trace $WEB_TRACE not in Tempo after 90 s (last answer $code)" otel-collector lgtm
  sleep 2
done

step "13. Redis down: a bearer call still answers 200"
compose stop redis >/dev/null 2>&1
status=$(call GET "$API/patient/me" -H "$(bearer patient1)")
expect 200 "the bearer call with Redis stopped"
compose start redis >/dev/null 2>&1
echo "200"

step "14. breaker: appointment stopped; 502 UPSTREAM_UNREACHABLE, then 503 SERVICE_UNAVAILABLE, Retry-After 10"
token=$(demo_token patient1)
compose stop appointment >/dev/null 2>&1
first="" last="" retry=""
for i in $(seq 1 20); do
  status=$(call GET "$API/patient/me" -H "Authorization: Bearer $token")
  [ -n "$first" ] || first="$status $(code_of)"
  last="$status $(code_of)"
  retry=$(header Retry-After)
  [ "$last" = "503 SERVICE_UNAVAILABLE" ] && break
done
[ "$first" = "502 UPSTREAM_UNREACHABLE" ] || fail "the first call to a stopped service answered $first"
[ "$last" = "503 SERVICE_UNAVAILABLE" ] && [ "$retry" = 10 ] \
  || fail "after $i calls the gateway answered $last (Retry-After ${retry:-none}), not an open breaker"
echo "first $first; after $i calls $last, Retry-After $retry"

echo "SMOKE OK"
