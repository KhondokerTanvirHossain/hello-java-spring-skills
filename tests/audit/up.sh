#!/usr/bin/env bash
# The audit smoke (GUIDE §17, scripts/build-audit.sh --up): a demo's appointment service audits through its
# outbox to appointment.audit.v1, the audit service stores it, and an auditor signs in to the console through
# Keycloak's login form. Proves the real sign-in (a SIGN_IN row from the oauth2Login flow itself), the search
# with the before and after of a change, the CSV export streamed through Tomcat, the chain verification, a
# signed digest, an activity record from gateway.activity.v1, the console's own rows, the refusal of a user
# without the role auditor, the health probes and the one-shot retention run.
# Usage: bash tests/audit/up.sh      (the audit and appointment images must exist: build-audit.sh --up builds them;
#   the flags server's is built here, under a smoke tag)
# The stack is the demo's own docker-compose.yml (which runs the audit service with the demo's settings: its
# topic, Kafka, Keycloak's realm demo and console client demo-audit, digests to a directory) with
# docker-compose.ports.yml over it (appointment on a host port: the smoke calls it without the gateway). It
# starts appointment and the audit service with what they need: their databases, Kafka, the flags server and
# Keycloak with its overlay and seed one-shots (the seed hands the console its client secret). No gateway:
# the console's sign-in goes to Keycloak's public address (auth.localhost:GATEWAY_PORT, the issuer), which
# curl reaches on Keycloak's own host port (--connect-to). Tokens for the API: Keycloak's direct grant for the
# seeded users (tests/lib/demo-auth.sh).
# Environment: AUDIT_SMOKE_DEMO (demo-servlet, the default, or demo); AUDIT_IMAGE and IMAGE (the audit and
#   appointment images; FLAGS_SERVER_IMAGE the flags server's, built here as
#   elioo-audit-smoke-flags-server:smoke when the caller sets none); host ports
#   POSTGRES_PORT, KEYCLOAK_PORT, APP_PORT, KAFKA_PORT, AUDIT_POSTGRES_PORT, AUDIT_PORT (the console; the seed
#   registers its redirect URI), FLAGS_PORT, FLAGS_DB_PORT, and GATEWAY_PORT (the issuer's port).
# On exit the stack and its volumes are removed (compose project elioo-audit-smoke), and the Keycloak
# one-shots' image it built and the flags server's, unless the caller set FLAGS_SERVER_IMAGE or
# SMOKE_KEEP_IMAGES=1; the other images stay unless SMOKE_RM_IMAGES=1.
set -euo pipefail
cd "$(dirname "$0")"
REPO=$(cd ../.. && pwd)
CONTRACT=$REPO/skills/elioo-java-style/platform/audit/src/test/resources/contract/activity-record-v1.json

export AUDIT_SMOKE_DEMO=${AUDIT_SMOKE_DEMO:-demo-servlet}
export AUDIT_IMAGE=${AUDIT_IMAGE:-elioo-audit-smoke-audit:smoke} IMAGE=${IMAGE:-elioo-audit-smoke-appointment:smoke}
export KEYCLOAK_OVERLAY_IMAGE=elioo-audit-smoke-keycloak-overlay:smoke
export POSTGRES_PORT=${POSTGRES_PORT:-56453} KEYCLOAK_PORT=${KEYCLOAK_PORT:-58191} APP_PORT=${APP_PORT:-58180} \
  KAFKA_PORT=${KAFKA_PORT:-59194} AUDIT_POSTGRES_PORT=${AUDIT_POSTGRES_PORT:-56454} \
  AUDIT_PORT=${AUDIT_PORT:-58190} FLAGS_PORT=${FLAGS_PORT:-58192} FLAGS_DB_PORT=${FLAGS_DB_PORT:-56455} \
  GATEWAY_PORT=${GATEWAY_PORT:-58189}
PROJECT=elioo-audit-smoke
# The flags server's image, which appointment needs: built here under a smoke tag unless the caller names one.
FLAGS_BUILT=0
if [ -z "${FLAGS_SERVER_IMAGE:-}" ]; then
  export FLAGS_SERVER_IMAGE=elioo-audit-smoke-flags-server:smoke
  FLAGS_BUILT=1
fi
DEMO_DIR=$REPO/$AUDIT_SMOKE_DEMO
CONSOLE=http://localhost:$AUDIT_PORT
# Keycloak's public address (the issuer the ID token names, the login form's action), reached on its host port.
KC=http://auth.localhost:$GATEWAY_PORT
KC_ROUTE=(--connect-to "auth.localhost:$GATEWAY_PORT:127.0.0.1:$KEYCLOAK_PORT")
ACTIVITY_TOPIC=gateway.activity.v1
WORK=$(mktemp -d)

compose() { docker compose -p "$PROJECT" --project-directory "$DEMO_DIR" -f "$DEMO_DIR/docker-compose.yml" \
  -f "$DEMO_DIR/docker-compose.ports.yml" "$@"; }
cleanup() {
  compose down -v --remove-orphans >/dev/null 2>&1 || true
  docker image rm -f "$KEYCLOAK_OVERLAY_IMAGE" >/dev/null 2>&1 || true
  if [ "$FLAGS_BUILT" = 1 ] && [ "${SMOKE_KEEP_IMAGES:-0}" != 1 ]; then
    docker image rm -f "$FLAGS_SERVER_IMAGE" >/dev/null 2>&1 || true
  fi
  if [ "${SMOKE_RM_IMAGES:-0}" = 1 ]; then
    docker image rm -f "$AUDIT_IMAGE" "$IMAGE" >/dev/null 2>&1 || true
  fi
  rm -rf "$WORK"
}
trap cleanup EXIT
step() { echo "== $*"; }
# To stderr as well: a fail inside $(...) would otherwise vanish into the variable.
fail() { echo "FAIL: $*" >&2; compose logs --tail 80 audit appointment keycloak >&2 || true; exit 1; }
now_ms() { perl -MTime::HiRes=time -e 'printf "%d\n", time * 1000'; }
kafka() { compose exec -T kafka "$@"; }
kcadm() { compose exec -T keycloak /opt/keycloak/bin/kcadm.sh "$@" --config /tmp/kcadm.config; }

free_kb=$(df -Pk . | awk 'NR == 2 { print $4 }')
[ "$free_kb" -ge $((5 * 1024 * 1024)) ] || fail "under 5 GB free ($((free_kb / 1024)) MB)"

# --- the demo's API, with tokens from Keycloak ------------------------------------------------------
# A fresh token for every call (Keycloak's tokens live 5 minutes), for a seeded user (patient1, doctor1).
# shellcheck source=tests/lib/demo-auth.sh
. "$REPO/tests/lib/demo-auth.sh"
token() {
  local t
  t=$(demo_token "$1")
  [ -n "$t" ] || fail "no token for $1: $(demo_token_answer "$1" | head -c 300)"
  echo "$t"
}
# $1 the JSON answer, $2 a field under its data: prints that field.
data_field() { python3 -c 'import json,sys; print(json.loads(sys.argv[1])["data"][sys.argv[2]])' "$1" "$2"; }
# api METHOD PATH USER [JSON]: prints the body, then the status on its own last line.
api() {
  local args=(-s -w '\n%{http_code}' -X "$1" "localhost:$APP_PORT$2" -H "Authorization: Bearer $(token "$3")")
  [ $# -lt 4 ] || args+=(-H 'Content-Type: application/json' -H "Idempotency-Key: $(uuidgen)" -d "$4")
  curl "${args[@]}"
}
expect_status() {  # $1 the answer of api, $2 the status, $3 what
  [ "$(echo "$1" | tail -1)" = "$2" ] || fail "$3 answered: $1"
}

wait_up() {  # $1 the URL, $2 what
  local health="" _
  for _ in $(seq 1 90); do
    health=$(curl -s "$1" || true)
    # The top-level status: a DOWN service with an UP component must not pass.
    if jq -e '.status == "UP"' <<<"$health" >/dev/null 2>&1; then echo "$2=UP"; return; fi
    sleep 2
  done
  fail "$2 never UP: ${health:-none}"
}

# --- the console, through Keycloak's login form ---------------------------------------------------
# sign_in USER PASSWORD JAR: opens the console, follows it to Keycloak's form, posts the user's password
# (on stdin, never a command line) and follows the redirects back. Prints the status of the page it lands on
# and leaves that page in $WORK/landing.html.
# Keycloak marks its cookies Secure on a *.localhost address; demo_kc_cookies keeps them for curl over HTTP.
sign_in() {
  local form action
  form=$(curl -sS -L "${KC_ROUTE[@]}" -c "$3" -b "$3" -D "$WORK/kc-headers" "$CONSOLE/audit") \
    || fail "the console did not lead to Keycloak"
  demo_kc_cookies "$WORK/kc-headers" "$3"
  action=$(printf '%s' "$form" | demo_form_action)
  case $action in "$KC"/realms/demo/*) ;; *) fail "no Keycloak login form for $1 (action: ${action:-none})" ;; esac
  printf '%s' "$2" | curl -sS -L "${KC_ROUTE[@]}" -c "$3" -b "$3" -o "$WORK/landing.html" -w '%{http_code}' \
    --data-urlencode "username=$1" --data-urlencode "password@-" --data-urlencode "credentialId=" "$action"
}
# console PATH: GET as the signed-in auditor; prints the body, then the status on its own last line.
console() { curl -sS -b "$JAR" -c "$JAR" -w '\n%{http_code}' "$CONSOLE$1"; }
# The page's CSRF token (every form carries it).
csrf() { python3 -c 'import re,sys; m = re.search(r"name=\"_csrf\" value=\"([^\"]+)\"", sys.stdin.read()); print(m.group(1) if m else "")'; }
# Every table row of a page, one line each, its cells joined by " | " (a change table's rows too).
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
# search_until WITHIN PATH LABEL PATTERN...: GETs the page until a row matches each grep -E pattern.
search_until() {
  local within=$1 path=$2 label=$3 from answer missing p; shift 3
  from=$(now_ms)
  while :; do
    answer=$(console "$path")
    [ "$(echo "$answer" | tail -1)" = 200 ] || fail "$label answered $(echo "$answer" | tail -1)"
    echo "$answer" | sed '$d' | rows > "$WORK/rows.txt"
    missing=""
    for p in "$@"; do grep -Eq -- "$p" "$WORK/rows.txt" || missing="$missing [$p]"; done
    [ -z "$missing" ] && { echo "$label: every row after $(( $(now_ms) - from ))ms"; return; }
    [ $(( $(now_ms) - from )) -lt $((within * 1000)) ] || { cat "$WORK/rows.txt" >&2; fail "$label lacks$missing after ${within}s"; }
    sleep 1
  done
}

step "1. stack up; appointment and audit healthy; the retention run exits 0"
if [ "$FLAGS_BUILT" = 1 ]; then
  bash "$REPO/scripts/build-flags-server.sh" --image "$FLAGS_SERVER_IMAGE" >/dev/null \
    || fail "scripts/build-flags-server.sh --image failed (build/flags-server-logs/image.log)"
fi
compose build -q overlay >/dev/null || fail "the Keycloak one-shots' image did not build"
compose down -v --remove-orphans >/dev/null 2>&1 || true
# The overlay one-shot gives the demo realm the audit console's client demo-audit and the role auditor
# (platform/keycloak/demo.env); the seed one-shot hands the console its secret; the topics job makes
# appointment.audit.v1 and gateway.activity.v1. The audit service starts after all three.
compose up -d --no-build appointment audit || fail "compose up failed"
for one_shot in overlay seed; do
  for _ in $(seq 1 240); do
    [ "$(compose ps -a --format '{{.State}} {{.ExitCode}}' "$one_shot")" = "exited 0" ] && break
    sleep 1
  done
  [ "$(compose ps -a --format '{{.State}} {{.ExitCode}}' "$one_shot")" = "exited 0" ] \
    || { compose logs --tail 40 "$one_shot" >&2; fail "the Keycloak $one_shot one-shot did not exit 0"; }
done
# Captured first: a grep -q that exits early would SIGPIPE compose logs, which pipefail reports as a failure.
overlay_log=$(compose logs --no-color overlay)
grep -q 'created client demo-audit$' <<<"$overlay_log" || fail "the overlay did not create client demo-audit"
kcadm config credentials --server http://localhost:8080 --realm master --user admin --password admin >/dev/null
demo_token_init || fail "could not read the conformance client's secret from Keycloak"
wait_up "localhost:$APP_PORT/actuator/health" "appointment health"
wait_up "$CONSOLE/actuator/health" "audit health"
wait_up "$CONSOLE/actuator/health/liveness" "audit liveness"
wait_up "$CONSOLE/actuator/health/readiness" "audit readiness"
rc=0
compose run --rm --no-deps -T -e AUDIT_DB_MIGRATION_USER=audit_owner -e AUDIT_DB_MIGRATION_PASSWORD=audit_owner_local \
  audit --elioo.audit.retention-run > "$WORK/retention.out" 2> "$WORK/retention.err" || rc=$?
[ "$rc" = 0 ] || { tail -20 "$WORK/retention.err" >&2; fail "the retention run exited $rc"; }
echo "retention run exit=0"

step "2. kcadm.sh: audit-smoke (role auditor) and audit-nobody (no role), complete for the User Profile"
SMOKE_PW=$(openssl rand -hex 12)
NOBODY_PW=$(openssl rand -hex 12)
create_user() {  # $1 username, $2 password: the password reaches jq in its environment and kcadm on stdin
  USER_PW=$2 jq -cn --arg u "$1" '{username: $u, enabled: true, email: ($u + "@example.org"),
      emailVerified: true, firstName: "Audit", lastName: "Smoke", requiredActions: [],
      credentials: [{type: "password", value: $ENV.USER_PW, temporary: false}]}' \
    | kcadm create users -r demo -f - >/dev/null 2>&1 || fail "kcadm could not create $1"
  local user required missing
  user=$(kcadm get users -r demo -q username="$1" -q exact=true | jq '.[0]')
  required=$(kcadm get users/profile -r demo \
    | jq -r '.attributes[] | select(.required.roles // [] | index("user")) | .name')
  missing=$(for a in $required; do
    jq -e --arg a "$a" '(.[$a] // .attributes[$a][0] // "") != ""' <<<"$user" >/dev/null || echo "$a"
  done)
  [ -z "$missing" ] || fail "$1 lacks the User Profile's required $missing"
  jq -e '.enabled and .emailVerified and (.requiredActions | length == 0)' <<<"$user" >/dev/null \
    || fail "$1 is not enabled and verified with no required actions"
  echo "$1: enabled, verified, no required actions, every required attribute ($(echo "$required" | paste -sd, -))"
}
create_user audit-smoke "$SMOKE_PW"
create_user audit-nobody "$NOBODY_PW"
kcadm add-roles -r demo --uusername audit-smoke --rolename auditor || fail "kcadm could not give audit-smoke the role auditor"

step "3. patient and doctor: profiles, a booking, the doctor accepts it and reads it by id"
DAY=$(python3 -c 'import datetime; print(datetime.datetime.now(datetime.timezone.utc).date() + datetime.timedelta(days=1))')
answer=$(api POST /api/v1/appointment/doctor/me doctor1 '{ "fullName": "Dr. Audit Smoke", "specialty": "Cardiology" }')
expect_status "$answer" 201 "doctor registration"
doctor_id=$(data_field "$(echo "$answer" | sed '$d')" id)
answer=$(api POST /api/v1/appointment/patient/me patient1 '{ "fullName": "Audit Patient", "dateOfBirth": "1990-04-12" }')
expect_status "$answer" 201 "patient registration"
patient_id=$(data_field "$(echo "$answer" | sed '$d')" id)
answer=$(api POST /api/v1/appointment/patient/appointments patient1 \
  "{ \"doctorId\": \"$doctor_id\", \"startsAt\": \"${DAY}T10:00:00Z\", \"reason\": \"Audit smoke\" }")
expect_status "$answer" 201 "booking"
appointment_id=$(data_field "$(echo "$answer" | sed '$d')" id)
expect_status "$(api POST "/api/v1/appointment/doctor/appointments/$appointment_id/accept" doctor1)" 200 "accept"
expect_status "$(api GET "/api/v1/appointment/doctor/appointments/$appointment_id" doctor1)" 200 "the doctor's read"
echo "patient=$patient_id doctor=$doctor_id appointment=$appointment_id"

step "4. audit-smoke signs in through Keycloak's form; the patient's trail within 10 s"
JAR=$WORK/smoke.jar
landed=$(sign_in audit-smoke "$SMOKE_PW" "$JAR")
[ "$landed" = 200 ] || { head -c 600 "$WORK/landing.html" >&2; fail "audit-smoke landed on $landed, not 200"; }
grep -q 'Audit trail' "$WORK/landing.html" || fail "audit-smoke did not land on the audit tab"
echo "signed in: 200, the audit tab"
search_until 10 "/audit?subjectId=$patient_id" "search by subject $patient_id" \
  "\| CREATED \| .*appointment $appointment_id" \
  "\| ACCEPTED \| .*appointment $appointment_id" \
  "^status \| REQUESTED \| CONFIRMED$" \
  "\| VIEWED \| VIEW_RECORD \| appointment $appointment_id"

step "5. the CSV export, verify, a digest written and downloaded"
code=$(curl -sS -b "$JAR" -o "$WORK/export.csv" -w '%{http_code}' \
  "$CONSOLE/audit/export.csv?subjectId=$patient_id&entityType=appointment")
[ "$code" = 200 ] || fail "the export answered $code"
python3 - "$WORK/export.csv" <<'PY' || fail "the export is not the header row, the column row and 3 data rows"
import csv, sys
text = open(sys.argv[1], encoding="utf-8", newline="").read()
rows = list(csv.reader(text.splitlines(keepends=True)))
assert len(rows[0]) == 1 and rows[0][0].startswith("# query: ") and "; exported at " in rows[0][0], rows[0]
assert "action" in rows[1] and "changes" in rows[1], rows[1]
actions = sorted(r[rows[1].index("action")] for r in rows[2:])
assert actions == ["ACCEPTED", "CREATED", "VIEWED"], actions
print("export: header row, column row, data rows", ", ".join(actions))
PY
page=$(console /verify)
token_csrf=$(echo "$page" | csrf)
[ -n "$token_csrf" ] || fail "the verify page has no CSRF token"
code=$(curl -sS -b "$JAR" -c "$JAR" -o "$WORK/verify.html" -w '%{http_code}' "$CONSOLE/verify" \
  --data-urlencode "_csrf=$token_csrf")
[ "$code" = 200 ] || fail "POST /verify answered $code"
grep -q 'Result: INTACT' "$WORK/verify.html" || { rows < "$WORK/verify.html" >&2; fail "verify did not report intact"; }
echo "verify: $(grep -o 'Checked [0-9]* rows[^<]*' "$WORK/verify.html" | head -1); INTACT"
token_csrf=$(console /digests | csrf)
code=$(curl -sS -L -b "$JAR" -c "$JAR" -o "$WORK/digests.html" -w '%{http_code}' "$CONSOLE/digests" \
  --data-urlencode "_csrf=$token_csrf")
[ "$code" = 200 ] || fail "POST /digests answered $code"
name=$(grep -oE 'Digest audit-heads-[0-9]{8}T[0-9]{6}Z\.json written' "$WORK/digests.html" | awk '{ print $2 }')
[ -n "$name" ] || fail "no digest written"
code=$(curl -sS -b "$JAR" -o "$WORK/digest.json" -w '%{http_code}' "$CONSOLE/digests/$name")
[ "$code" = 200 ] || fail "the digest download answered $code"
# The signature is checked with the key the service runs with: in Python's environment, never in a file or
# on a command line, never printed.
DIGEST_KEY=$(compose exec -T audit printenv AUDIT_DIGEST_KEY) \
  python3 - "$WORK/digest.json" <<'PY' || fail "the downloaded digest is not signed with the service's key"
import datetime, hashlib, hmac, json, os, sys
digest = json.load(open(sys.argv[1], encoding="utf-8"))
key = os.environ["DIGEST_KEY"].strip().encode("utf-8")
at = datetime.datetime.fromisoformat(digest["createdAt"].replace("Z", "+00:00"))
canonical = json.dumps({"createdAt": at.strftime("%Y-%m-%dT%H:%M:%S.%fZ"),
                        "heads": [{"lastHash": h["lastHash"], "lastSeq": h["lastSeq"], "stream": h["stream"]}
                                  for h in digest["heads"]]}, separators=(",", ":"), ensure_ascii=False)
expected = hmac.new(key, canonical.encode("utf-8"), hashlib.sha256).hexdigest()
assert hmac.compare_digest(expected, digest["signature"]), "signature mismatch"
streams = sorted(h["stream"] for h in digest["heads"])
assert "console" in streams and any(s.startswith("appointment.audit.v1:") for s in streams), streams
print("digest:", len(streams), "heads (" + ", ".join(streams) + "), HMAC-SHA-256 valid")
PY

step "6. activity records on $ACTIVITY_TOPIC; the activity tab shows them, routes masked, within 10 s"
# activity_record [USER ROUTE]: the contract's record at the current time, with another user and route if given.
activity_record() {
  python3 -c '
import datetime, json, sys
record = json.load(open(sys.argv[1], encoding="utf-8"))
record["time"] = datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")
if len(sys.argv) > 2:
    record["userId"], record["route"] = sys.argv[2], sys.argv[3]
print(json.dumps(record, separators=(",", ":")))' "$CONTRACT" "$@"
}
ere() { printf '%s' "$1" | sed 's/[{}]/\\&/g'; }  # a masked route as a grep -E pattern
record=$(activity_record)
activity_user=$(jq -r .userId <<<"$record")
route=$(jq -r .route <<<"$record")
# An older emitter's record: a raw UUID and a number in the route, and a query string.
raw_user=$(uuidgen | tr '[:upper:]' '[:lower:]')
raw_id=$(uuidgen | tr '[:upper:]' '[:lower:]')
raw=$(activity_record "$raw_user" "/api/v2/appointment/patient/bookings/$raw_id/notes/42?token=smoke-secret&page=2")
masked="/api/v2/appointment/patient/bookings/{id}/notes/{id}"
printf '%s\n%s\n' "$record" "$raw" \
  | kafka /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server kafka:9092 --topic "$ACTIVITY_TOPIC"
search_until 10 "/activity?userId=$activity_user" "activity of $activity_user" \
  "^[^|]+ \| $activity_user \| [^|]+ \| GET \| $(ere "$route") \| 200 \|"
search_until 10 "/activity?userId=$raw_user" "activity of $raw_user (raw route)" \
  "^[^|]+ \| $raw_user \| [^|]+ \| GET \| $(ere "$masked") \| 200 \|"
if grep -Eq -- "$raw_id|smoke-secret|page=2" "$WORK/rows.txt"; then fail "the raw route was stored unmasked"; fi
echo "raw route stored as $masked"

step "7. the console's own rows: SIGN_IN, SEARCH, EXPORT, VERIFY, DIGEST_WRITE"
search_until 10 "/audit?entityType=console" "search by entity type console" \
  "\| AUDITOR \| [^|]*auditor[^|]* \| SIGN_IN \|" "\| SEARCH \|" "\| EXPORT \|" "\| VERIFY \|" "\| DIGEST_WRITE \|"

step "8. audit-nobody signs in and is refused"
landed=$(sign_in audit-nobody "$NOBODY_PW" "$WORK/nobody.jar")
[ "$landed" = 403 ] || { head -c 600 "$WORK/landing.html" >&2; fail "audit-nobody landed on $landed, not 403"; }
echo "audit-nobody: 403"
search_until 10 "/audit?entityType=console" "the refusal on the trail" "\| SIGN_IN_REFUSED \|"

echo "AUDIT SMOKE OK"
