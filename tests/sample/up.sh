#!/usr/bin/env bash
# Smoke test for the rendered sample (build-sample.sh --up): the image, the compose stack, a real
# token from the mock issuer, a create, its retry with the same Idempotency-Key (P44), a read
# through the API, JSON logs on stdout (P43).
# Usage: bash tests/sample/up.sh <rendered sample dir>
# The compose project, the image tag and the three host ports can be set from the environment, so
# two checkouts can run the smoke test side by side on one Docker daemon:
#   SMOKE_PROJECT, SMOKE_IMAGE, POSTGRES_PORT, AUTH_PORT, APP_PORT (defaults below).
set -euo pipefail
cd "$1"

export IMAGE=${SMOKE_IMAGE:-elioo-sample-meds:smoke}
export POSTGRES_PORT=${POSTGRES_PORT:-55433} AUTH_PORT=${AUTH_PORT:-58090} APP_PORT=${APP_PORT:-58080}
PROJECT=${SMOKE_PROJECT:-elioo-sample-smoke}
compose() { docker compose -p "$PROJECT" --profile app "$@"; }
cleanup() { compose down -v --remove-orphans >/dev/null 2>&1 || true; }
trap cleanup EXIT
step() { echo "== $*"; }

step "image"
docker build -q -t "$IMAGE" . >/dev/null
uid=$(docker run --rm --entrypoint id "$IMAGE" -u)
[ "$uid" = "10001" ] || { echo "FAIL: the image runs as uid $uid, not 10001"; exit 1; }
echo "uid=$uid"

step "stack"
cleanup
compose up -d --no-build
for i in $(seq 1 90); do
  health=$(curl -s "localhost:$APP_PORT/actuator/health" || true)
  case $health in *'"UP"'*) break ;; esac
  sleep 2
done
case ${health:-} in *'"UP"'*) echo "health=UP" ;; *) echo "FAIL: health never UP: ${health:-none}"; compose logs --tail 80 meds; exit 1 ;; esac

step "token from the mock issuer (issuer as the service sees it: http://mock-auth:8080/default)"
token=$(curl -s -H "Host: mock-auth:8080" -X POST "localhost:$AUTH_PORT/default/token" \
  -d grant_type=client_credentials -d client_id=smoke-user -d client_secret=any -d role=PATIENT \
  | python3 -c 'import json,sys; print(json.load(sys.stdin)["access_token"])')
[ -n "$token" ] || { echo "FAIL: no token"; exit 1; }

step "no token is 401"
code=$(curl -s -o /dev/null -w '%{http_code}' "localhost:$APP_PORT/api/v1/meds/patient/readings?type=EXAMPLE")
[ "$code" = "401" ] || { echo "FAIL: no-token request answered $code"; exit 1; }

step "seed the caller's patient row"
compose exec -T postgres psql -q -U elioo -d meds -c \
  "INSERT INTO meds.patient (id, identity) VALUES (gen_random_uuid(), 'smoke-user')"

step "create"
key=$(uuidgen)
create() {
  curl -s -w '\n%{http_code}' -X POST "localhost:$APP_PORT/api/v1/meds/patient/readings" \
    -H "Authorization: Bearer $token" -H 'Content-Type: application/json' -H "Idempotency-Key: $key" \
    -d '{ "type": "EXAMPLE", "value": 120 }'
}
created=$(create)
[ "$(echo "$created" | tail -1)" = "201" ] || { echo "FAIL: create answered: $created"; compose logs --tail 80 meds; exit 1; }
id=$(echo "$created" | head -1 | python3 -c 'import json,sys; print(json.load(sys.stdin)["data"]["id"])')
echo "created id=$id"

step "retry with the same key"
retried=$(create)
[ "$(echo "$retried" | tail -1)" = "201" ] || { echo "FAIL: retry answered: $retried"; compose logs --tail 80 meds; exit 1; }
retry_id=$(echo "$retried" | head -1 | python3 -c 'import json,sys; print(json.load(sys.stdin)["data"]["id"])')
[ "$retry_id" = "$id" ] || { echo "FAIL: the retry answered id $retry_id, not $id"; exit 1; }
echo "replayed id=$retry_id"

step "list contains it"
listed=$(curl -s "localhost:$APP_PORT/api/v1/meds/patient/readings?type=EXAMPLE" -H "Authorization: Bearer $token")
echo "$listed" | grep -q "$id" || { echo "FAIL: list does not contain $id: $listed"; exit 1; }

step "JSON logs on stdout"
# The image runs without the local profile, as production does: every line it logs is one JSON
# object (GUIDE §7, P43). Other output (the JVM's, a library's own stderr) is not checked.
compose logs --no-log-prefix meds | python3 -c '
import json, sys
lines = []
for raw in sys.stdin:
    raw = raw.strip()
    if not raw.startswith("{"):
        continue
    try:
        line = json.loads(raw)
    except ValueError:
        continue
    if isinstance(line, dict):
        lines.append(line)
fail = []
if not any(str(line.get("message", "")).startswith("Request received") for line in lines):
    fail.append("no JSON line whose message starts with Request received")
if not any(line.get("userId") == "smoke-user" for line in lines):
    fail.append("no JSON line carries the caller userId smoke-user")
expected = {"service.name": "meds", "service.version": "local", "deployment.environment": "local"}
for line in lines:
    wrong = {k: line.get(k) for k, v in expected.items() if line.get(k) != v}
    if wrong:
        fail.append("a JSON line has %s: %s" % (wrong, str(line.get("message", ""))[:80]))
        break
for f in fail:
    print("FAIL: " + f)
if fail:
    sys.exit(1)
print("json lines=%d" % len(lines))
' || { compose logs --tail 40 meds; exit 1; }

echo "SMOKE OK"
