#!/usr/bin/env bash
# Messaging smoke for a demo (spec §5.8, GUIDE §16): appointment publishes appointment.appointment.v1
# through its outbox, reporting keeps appointment_view from it and serves the daily counts. Proves the
# copy (a booking and a cancel reach it), the catch-up (bookings made while reporting is down), the
# rebuild (truncate, reset the group's offsets, start), the dead letter (a malformed record goes to
# reporting.dlt.appointment.appointment.v1 with the error class and no message, and the partition moves
# on) and dlt-replay.sh's refusal of a compacted source topic without --key (exit 2).
# Usage: bash tests/messaging/demo-smoke.sh <demo dir>     (demo or demo-servlet)
# The demo's docker-compose.yml with docker-compose.ports.yml over it (the two services on host ports: the smoke
# calls them without the gateway), starting appointment, reporting and the Keycloak seed with what they need
# (their databases, Kafka, the flags server, Keycloak). Tokens: Keycloak's direct grant for the seeded users
# (tests/lib/demo-auth.sh). The flags server's image is built here
# as elioo-messaging-smoke-flags-server:smoke, unless the caller sets FLAGS_SERVER_IMAGE.
# Host ports, the compose project and the image tags can be set from the environment; the defaults stay
# clear of tests/sample/up.sh and its --up runs:
#   SMOKE_PROJECT, SMOKE_APPOINTMENT_IMAGE, SMOKE_REPORTING_IMAGE, POSTGRES_PORT, REPORTING_POSTGRES_PORT,
#   KEYCLOAK_PORT, APP_PORT, REPORTING_PORT, KAFKA_PORT, KAFKA_UI_PORT, FLAGS_PORT, FLAGS_DB_PORT.
# On exit the stack and its volumes are removed, then the images it built (the two services', the flags server's
# and the Keycloak one-shots'; SMOKE_KEEP_IMAGES=1 keeps them, to iterate; a FLAGS_SERVER_IMAGE the caller set is never removed). Docker's build cache is shared with every
# other build on the machine and is left alone; SMOKE_PRUNE_BUILD_CACHE=1 prunes it too, when the disk is short.
set -euo pipefail
REPO=$(cd "$(dirname "$0")/../.." && pwd)
cd "$1"

export IMAGE=${SMOKE_APPOINTMENT_IMAGE:-elioo-messaging-smoke-appointment:smoke}
export REPORTING_IMAGE=${SMOKE_REPORTING_IMAGE:-elioo-messaging-smoke-reporting:smoke}
export KEYCLOAK_OVERLAY_IMAGE=elioo-messaging-smoke-keycloak-overlay:smoke
export POSTGRES_PORT=${POSTGRES_PORT:-55443} REPORTING_POSTGRES_PORT=${REPORTING_POSTGRES_PORT:-55444} \
  KEYCLOAK_PORT=${KEYCLOAK_PORT:-58091} APP_PORT=${APP_PORT:-58081} REPORTING_PORT=${REPORTING_PORT:-58082} \
  KAFKA_PORT=${KAFKA_PORT:-59094} KAFKA_UI_PORT=${KAFKA_UI_PORT:-58085} FLAGS_PORT=${FLAGS_PORT:-58092} \
  FLAGS_DB_PORT=${FLAGS_DB_PORT:-55445}
PROJECT=${SMOKE_PROJECT:-elioo-messaging-smoke}
FLAGS_BUILT=0
if [ -z "${FLAGS_SERVER_IMAGE:-}" ]; then
  export FLAGS_SERVER_IMAGE=elioo-messaging-smoke-flags-server:smoke
  FLAGS_BUILT=1
fi
TOPIC=appointment.appointment.v1
DLT=reporting.dlt.$TOPIC
KBIN=/opt/kafka/bin

compose() { docker compose -p "$PROJECT" -f docker-compose.yml -f docker-compose.ports.yml "$@"; }
cleanup() {
  compose down -v --remove-orphans >/dev/null 2>&1 || true
  if [ "${SMOKE_KEEP_IMAGES:-0}" != 1 ]; then
    docker image rm -f "$IMAGE" "$REPORTING_IMAGE" "$KEYCLOAK_OVERLAY_IMAGE" >/dev/null 2>&1 || true
    if [ "$FLAGS_BUILT" = 1 ]; then docker image rm -f "$FLAGS_SERVER_IMAGE" >/dev/null 2>&1 || true; fi
  fi
  if [ "${SMOKE_PRUNE_BUILD_CACHE:-0}" = 1 ]; then
    docker builder prune -f >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT
step() { echo "== $*"; }
fail() { echo "FAIL: $*"; compose logs --tail 60 appointment reporting || true; exit 1; }
now_ms() { perl -MTime::HiRes=time -e 'printf "%d\n", time * 1000'; }
kafka() { compose exec -T kafka "$@"; }
# The container itself: compose start would first run the one-shot topic jobs reporting depends on again.
start_reporting() { docker start "$(compose ps -aq reporting)" > /dev/null; }

# Two images of about 450 MB each, plus their build cache.
free_kb=$(df -Pk . | awk 'NR == 2 { print $4 }')
[ "$free_kb" -ge $((5 * 1024 * 1024)) ] || { echo "FAIL: under 5 GB free ($((free_kb / 1024)) MB)"; exit 1; }

# A fresh token for every call: Keycloak's tokens live 5 minutes, and the smoke takes longer. token USER: a
# seeded user's (patient1, doctor1, admin1), through Keycloak's direct grant on its host port.
# shellcheck source=tests/lib/demo-auth.sh
. "$REPO/tests/lib/demo-auth.sh"
token() {
  local t
  t=$(demo_token "$1")
  [ -n "$t" ] || fail "no token for $1: $(demo_token_answer "$1" | head -c 300)"
  echo "$t"
}
# $1 the JSON answer, $2 a field under its data ("id"): prints that field.
data_field() { python3 -c 'import json,sys; print(json.loads(sys.argv[1])["data"][sys.argv[2]])' "$1" "$2"; }

# Succeeds only when the TOP-LEVEL "status" of a /actuator/health body (stdin) is UP: a nested component's
# "status":"UP" in a DOWN answer does not count.
health_up() {
  python3 -c 'import json,sys; sys.exit(0 if json.load(sys.stdin).get("status") == "UP" else 1)' 2>/dev/null
}

wait_up() {  # $1 the host port, $2 the service
  local health="" i
  for i in $(seq 1 90); do
    health=$(curl -s "localhost:$1/actuator/health" || true)
    if echo "$health" | health_up; then echo "$2 health=UP"; return; fi
    sleep 2
  done
  fail "$2 health never UP: ${health:-none}"
}

book() {  # prints the new appointment's id
  local answer
  answer=$(curl -s -w '\n%{http_code}' -X POST "localhost:$APP_PORT/api/v1/appointment/patient/appointments" \
    -H "Authorization: Bearer $(token patient1)" -H 'Content-Type: application/json' \
    -H "Idempotency-Key: $(uuidgen)" \
    -d "{ \"doctorId\": \"$doctor_id\", \"startsAt\": \"${DAY}T10:00:00Z\", \"reason\": \"Messaging smoke\" }")
  [ "$(echo "$answer" | tail -1)" = "201" ] || fail "booking answered: $answer"
  data_field "$(echo "$answer" | sed '$d')" id
}

cancel() {
  local code
  code=$(curl -s -o /dev/null -w '%{http_code}' -X POST \
    "localhost:$APP_PORT/api/v1/appointment/patient/appointments/$1/cancel" \
    -H "Authorization: Bearer $(token patient1)")
  [ "$code" = "200" ] || fail "cancel of $1 answered $code"
}

# The doctor's live appointments on DAY, from reporting's copy (0 when the doctor has no entry).
count() {
  curl -s "localhost:$REPORTING_PORT/api/v1/reporting/admin/appointments/daily-counts?from=$DAY&to=$DAY" \
    -H "Authorization: Bearer $(token admin1)" \
    | python3 -c '
import json, sys
try:
    rows = json.load(sys.stdin)["data"]
    print(sum(r["count"] for r in rows if r["doctorId"] == sys.argv[1] and r["day"] == sys.argv[2]))
except Exception:
    print("unreadable")' "$doctor_id" "$DAY" || echo unreadable
}

expect_count() {  # $1 the count, $2 within seconds, measured from $3 (ms; default now)
  local want=$1 within=$2 from=${3:-$(now_ms)} got=""
  while :; do
    got=$(count)
    [ "$got" = "$want" ] && { echo "count=$got after $(( ($(now_ms) - from) ))ms"; return; }
    [ $(( $(now_ms) - from )) -lt $((within * 1000)) ] || fail "count is ${got:-none}, not $want, after ${within}s"
    sleep 0.25
  done
}

step "1. images, stack, health"
if [ "$FLAGS_BUILT" = 1 ]; then
  bash "$REPO/scripts/build-flags-server.sh" --image "$FLAGS_SERVER_IMAGE" >/dev/null \
    || fail "scripts/build-flags-server.sh --image failed (build/flags-server-logs/image.log)"
fi
compose build -q appointment reporting overlay
compose down -v --remove-orphans >/dev/null 2>&1 || true
compose up -d --no-build appointment reporting seed
wait_up "$APP_PORT" appointment
wait_up "$REPORTING_PORT" reporting
for _ in $(seq 1 120); do
  [ "$(compose ps -a --format '{{.State}} {{.ExitCode}}' seed)" = "exited 0" ] && break
  sleep 1
done
[ "$(compose ps -a --format '{{.State}} {{.ExitCode}}' seed)" = "exited 0" ] || fail "the Keycloak seed did not exit 0"
demo_token_init || fail "could not read the conformance client's secret from Keycloak"

step "2. tokens; the doctor and the patient register"
DAY=$(python3 -c 'import datetime; print(datetime.datetime.now(datetime.timezone.utc).date() + datetime.timedelta(days=1))')
registered=$(curl -s -w '\n%{http_code}' -X POST "localhost:$APP_PORT/api/v1/appointment/doctor/me" \
  -H "Authorization: Bearer $(token doctor1)" -H 'Content-Type: application/json' \
  -d '{ "fullName": "Dr. Smoke Test", "specialty": "Cardiology" }')
[ "$(echo "$registered" | tail -1)" = "201" ] || fail "doctor registration answered: $registered"
doctor_id=$(data_field "$(echo "$registered" | sed '$d')" id)
registered=$(curl -s -w '\n%{http_code}' -X POST "localhost:$APP_PORT/api/v1/appointment/patient/me" \
  -H "Authorization: Bearer $(token patient1)" -H 'Content-Type: application/json' \
  -d '{ "fullName": "Smoke Patient", "dateOfBirth": "1990-04-12" }')
[ "$(echo "$registered" | tail -1)" = "201" ] || fail "patient registration answered: $registered"
token admin1 > /dev/null
echo "doctor=$doctor_id day=$DAY"

step "3. a booking reaches the copy within 5 s"
first=$(book)
expect_count 1 5

step "4. its cancel reaches the copy within 5 s"
cancel "$first"
expect_count 0 5

step "5. catch-up: two bookings while reporting is down, counted within 15 s of its start"
compose stop reporting
second=$(book)
book > /dev/null
started=$(now_ms)
start_reporting
wait_up "$REPORTING_PORT" reporting
expect_count 2 15 "$started"

step "6. rebuild: truncate the view, reset the group's offsets, start; the count is 2 again within 15 s"
compose stop reporting
compose exec -T reporting-postgres psql -q -U elioo -d reporting -c 'TRUNCATE reporting.appointment_view'
kafka "$KBIN/kafka-consumer-groups.sh" --bootstrap-server kafka:9092 --group reporting \
  --reset-offsets --to-earliest --topic "$TOPIC" --execute
started=$(now_ms)
start_reporting
wait_up "$REPORTING_PORT" reporting
expect_count 2 15 "$started"

step "7. a malformed record goes to $DLT and the partition moves on"
printf '%s\tnot-json\n' "$second" \
  | kafka "$KBIN/kafka-console-producer.sh" --bootstrap-server kafka:9092 --topic "$TOPIC" \
      --reader-property parse.key=true
dead=0; from=$(now_ms)
while :; do
  dead=$(kafka "$KBIN/kafka-get-offsets.sh" --bootstrap-server kafka:9092 --topic "$DLT" 2>/dev/null \
    | awk -F: '{ n += $NF } END { print n + 0 }')
  [ "$dead" -ge 1 ] && break
  [ $(( $(now_ms) - from )) -lt 15000 ] || fail "no dead letter in $DLT after 15s"
  sleep 0.5
done
[ "$dead" = 1 ] || fail "$DLT holds $dead records, not 1"
headers=$(kafka "$KBIN/kafka-console-consumer.sh" --bootstrap-server kafka:9092 --topic "$DLT" --from-beginning \
  --max-messages 1 --timeout-ms 10000 --formatter-property print.headers=true 2>/dev/null | LC_ALL=C tr -d '\000' || true)
case $headers in *kafka_dlt-exception-fqcn:*) ;; *) fail "the dead letter has no kafka_dlt-exception-fqcn header: $headers" ;; esac
case $headers in *kafka_dlt-exception-message*) fail "the dead letter carries kafka_dlt-exception-message" ;; esac
case $headers in *kafka_dlt-exception-stacktrace*) fail "the dead letter carries kafka_dlt-exception-stacktrace" ;; esac
echo "dead letters=1, kafka_dlt-exception-fqcn present, no kafka_dlt-exception-message or -stacktrace"
cancel "$second"
expect_count 1 5

step "8. dlt-replay.sh refuses the compacted source topic without --key"
# The demo's copy of the platform script runs where the Kafka tools are: in the broker's container.
rc=0
refusal=$(kafka bash -s -- "$DLT" --bootstrap kafka:9092 < kafka/dlt-replay.sh 2>&1 > /dev/null) || rc=$?
[ "$rc" = 2 ] || fail "dlt-replay.sh without --key exited $rc, not 2: $refusal"
echo "dlt-replay.sh exit=2: $(echo "$refusal" | head -1)"

echo "MESSAGING SMOKE OK"
