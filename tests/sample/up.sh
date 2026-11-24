#!/usr/bin/env bash
# Smoke test for the rendered sample (build-sample.sh --up): the image, the compose stack, a real
# token from the mock issuer, a create and a read through the API, logs on the mounted volume.
# Usage: bash tests/sample/up.sh <rendered sample dir>
set -euo pipefail
cd "$1"

export IMAGE=elioo-sample-meds:smoke
export POSTGRES_PORT=55433 AUTH_PORT=58090 APP_PORT=58080
PROJECT=elioo-sample-smoke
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
created=$(curl -s -w '\n%{http_code}' -X POST "localhost:$APP_PORT/api/v1/meds/patient/readings" \
  -H "Authorization: Bearer $token" -H 'Content-Type: application/json' \
  -d '{ "type": "EXAMPLE", "value": 120 }')
[ "$(echo "$created" | tail -1)" = "201" ] || { echo "FAIL: create answered: $created"; compose logs --tail 80 meds; exit 1; }
id=$(echo "$created" | head -1 | python3 -c 'import json,sys; print(json.load(sys.stdin)["data"]["id"])')
echo "created id=$id"

step "list contains it"
listed=$(curl -s "localhost:$APP_PORT/api/v1/meds/patient/readings?type=EXAMPLE" -H "Authorization: Bearer $token")
echo "$listed" | grep -q "$id" || { echo "FAIL: list does not contain $id: $listed"; exit 1; }

step "logs on the mounted volume, written by uid 10001"
compose exec -T meds sh -c 'test -s /var/log/elioo/meds/app-json.log && grep -q "Request received" /var/log/elioo/meds/app-json.log' \
  || { echo "FAIL: no request lines in /var/log/elioo/meds/app-json.log"; exit 1; }
compose exec -T meds sh -c 'grep -q "smoke-user" /var/log/elioo/meds/app-json.log' \
  || { echo "FAIL: no line carries the caller's userId"; exit 1; }

echo "SMOKE OK"
