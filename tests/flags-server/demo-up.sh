#!/usr/bin/env bash
# Smoke test for a demo against the flags server (build-flags-server.sh --demo <dir>): the demo's
# image and compose stack with the flags server, the demo's registration of its route flags, and a
# route switched off and on again from the console, as a person would.
# Usage: bash tests/flags-server/demo-up.sh <demo dir (with Dockerfile and docker-compose.yml)>
# Needs the flags server's image, elioo-flags-server:local (build-flags-server.sh builds it). The demo's
# docker-compose.yml with docker-compose.ports.yml over it (appointment on a host port: the smoke calls it
# without the gateway), starting appointment, the flags server and the Keycloak seed with what they need; the
# token is Keycloak's direct grant for the seeded patient1 (tests/lib/demo-auth.sh).
# Every HTTP call tolerates a transport error (curl's code 000), so a wait retries it and a check
# names it in its FAIL line.
set -euo pipefail
REPO=$(cd "$(dirname "$0")/../.." && pwd)
[ $# -eq 1 ] && [ -f "$1/Dockerfile" ] && [ -f "$1/docker-compose.yml" ] || {
  echo "usage: $0 <demo dir (with Dockerfile and docker-compose.yml)>" >&2
  exit 2
}
cd "$1"

export IMAGE=${IMAGE:-elioo-demo-appointment:flags-smoke}
export FLAGS_SERVER_IMAGE=${FLAGS_SERVER_IMAGE:-elioo-flags-server:local}
export KEYCLOAK_OVERLAY_IMAGE=elioo-demo-flags-keycloak-overlay:flags-smoke
# Host ports: apart from the sample smoke's (elioo-sample-smoke) and the server smoke's
# (elioo-flags-smoke), so the three can run at once; each can be moved from the environment.
export POSTGRES_PORT=${POSTGRES_PORT:-55443} KEYCLOAK_PORT=${KEYCLOAK_PORT:-58093} APP_PORT=${APP_PORT:-58083}
export FLAGS_DB_PORT=${FLAGS_DB_PORT:-55446} FLAGS_PORT=${FLAGS_PORT:-58096} KAFKA_PORT=${KAFKA_PORT:-59096}
PROJECT=elioo-demo-flags
APP=http://localhost:$APP_PORT
FLAGS=http://localhost:$FLAGS_PORT
ROUTE=/api/v1/appointment/patient/doctors
FLAG=route.GET.$ROUTE
GROUP=appointment
# The local values of docker-compose.yml; no real environment shares them.
READ_TOKEN=local-read-token-0123456789-abcdefghijkl
TEMP_PASSWORD=Temporary-Pass-1
NEW_PASSWORD=Demo-Admin-Pass-2
JAR=$(mktemp)
BODY=$(mktemp)
compose() { docker compose -p "$PROJECT" -f docker-compose.yml -f docker-compose.ports.yml "$@"; }
down() { compose down -v --remove-orphans >/dev/null 2>&1 || true; }
cleanup() {
  down
  # The images this run built (the demo's, about 450 MB, and the Keycloak one-shots'); FLAGS_SMOKE_KEEP_IMAGE=1
  # keeps them.
  [ "${FLAGS_SMOKE_KEEP_IMAGE:-0}" = 1 ] || docker image rm -f "$IMAGE" "$KEYCLOAK_OVERLAY_IMAGE" >/dev/null 2>&1 || true
  rm -f "$JAR" "$BODY"
}
trap cleanup EXIT
step() { echo "== $*"; }
# The reason goes last, so the tail of the log the harness prints shows it.
die() {
  compose logs --tail 60 appointment flags-server 2>/dev/null || true
  echo "FAIL: $*"
  exit 1
}
# The _csrf token of a page fetched with the cookie jar.
csrf_of() { sed -nE 's/.*name="_csrf"[[:space:]]+value="([^"]+)".*/\1/p' | head -1; }
# Succeeds only when the TOP-LEVEL "status" of a /actuator/health body (stdin) is UP: a nested component's
# "status":"UP" in a DOWN answer does not count.
health_up() {
  python3 -c 'import json,sys; sys.exit(0 if json.load(sys.stdin).get("status") == "UP" else 1)' 2>/dev/null
}
# Waits up to $1 seconds for a URL's health to be UP.
wait_up() {
  local health="" _
  for _ in $(seq 1 "$1"); do
    health=$(curl -s "$2/actuator/health" || true)
    if health_up <<<"$health"; then echo "$2 health=UP"; return 0; fi
    sleep 1
  done
  die "$2 health never UP: ${health:-none}"
}
# The route's status code (000: no answer); its body in $BODY.
call_route() {
  : > "$BODY"
  curl -s -o "$BODY" -w '%{http_code}' "$APP$ROUTE" -H "Authorization: Bearer $token" || true
}
# A console request with the cookie jar: prints "<status> <redirect target>" (000: no answer).
console() { curl -s -o /dev/null -w '%{http_code} %{redirect_url}' -b "$JAR" -c "$JAR" "$@" || true; }
# Dies unless a console answer is a 2xx, or a 3xx that does not send the browser to sign in.
console_ok() {
  local code=${2%% *} location=${2#* }
  case $code in
    2??) ;;
    3??) case $location in *"/login"*) die "$1 redirected to sign-in ($location)" ;; esac ;;
    *) die "$1 answered $code" ;;
  esac
}
# The console's own toggle request (same origin), op=enable or op=disable.
toggle() {
  console -G "$FLAGS/ff4j-console/features" --data-urlencode "op=$1" --data-urlencode "uid=$FLAG" \
    -H "Origin: $FLAGS"
}

step "image"
docker build -q -t "$IMAGE" . >/dev/null || die "docker build of the demo's image failed"
compose build -q overlay >/dev/null || die "the Keycloak one-shots' image did not build"
echo "$IMAGE $KEYCLOAK_OVERLAY_IMAGE"

step "stack: the demo, its database and Kafka, the flags server and its database, Keycloak and its seed"
down
# Only these and what they depend on (their databases, Kafka for the outbox, Keycloak): the rest of the
# platform (the gateway, reporting, the audit service) is not started here.
compose up -d --no-build appointment flags-server seed || die "compose up failed"
wait_up 180 "$FLAGS"
wait_up 180 "$APP"
for _ in $(seq 1 120); do
  [ "$(compose ps -a --format '{{.State}} {{.ExitCode}}' seed)" = "exited 0" ] && break
  sleep 1
done
[ "$(compose ps -a --format '{{.State}} {{.ExitCode}}' seed)" = "exited 0" ] || die "the Keycloak seed did not exit 0"

step "a token for patient1 (role patient) from Keycloak's direct grant"
# shellcheck source=tests/lib/demo-auth.sh
. "$REPO/tests/lib/demo-auth.sh"
demo_token_init || die "could not read the conformance client's secret from Keycloak"
token=$(demo_token patient1)
[ -n "$token" ] || die "no token for patient1 from Keycloak"

step "GET $ROUTE answers 200"
code=$(call_route)
[ "$code" = "200" ] || die "the route answered $code: $(cat "$BODY")"

step "within 30 s the demo has registered $FLAG in group $GROUP"
registered=""
for _ in $(seq 1 30); do
  if curl -s -H "Authorization: Bearer $READ_TOKEN" "$FLAGS/ff4j/store/groups/$GROUP" \
      | python3 -c 'import json,sys; sys.exit(0 if any(f["uid"]==sys.argv[1] for f in json.load(sys.stdin)) else 1)' "$FLAG" \
      2>/dev/null; then
    registered=yes
    break
  fi
  sleep 1
done
[ -n "$registered" ] || die "$FLAG is not in group $GROUP after 30 s: the demo did not register"
echo "registered"

step "sign in to the console as the bootstrap admin, then change the temporary password"
csrf=$( (curl -s -c "$JAR" "$FLAGS/login" || true) | csrf_of)
[ -n "$csrf" ] || die "no CSRF token on /login"
console_ok "sign-in" "$(console "$FLAGS/login" \
  --data-urlencode "username=admin" --data-urlencode "password=$TEMP_PASSWORD" --data-urlencode "_csrf=$csrf")"
csrf=$( (curl -s -b "$JAR" -c "$JAR" "$FLAGS/account/password" || true) | csrf_of)
[ -n "$csrf" ] || die "no CSRF token on /account/password"
console_ok "the password change" "$(console "$FLAGS/account/password" \
  --data-urlencode "current=$TEMP_PASSWORD" --data-urlencode "password=$NEW_PASSWORD" \
  --data-urlencode "confirm=$NEW_PASSWORD" --data-urlencode "_csrf=$csrf")"

step "disable $FLAG from the console"
console_ok "the console's disable" "$(toggle disable)"

step "within 15 s the route answers 503 FEATURE_DISABLED"
code=""
for _ in $(seq 1 15); do
  code=$(call_route)
  [ "$code" = "503" ] && grep -q '"code":"FEATURE_DISABLED"' "$BODY" && break
  sleep 1
done
[ "$code" = "503" ] && grep -q '"code":"FEATURE_DISABLED"' "$BODY" \
  || die "the route still answers $code 15 s after the flag went off: $(cat "$BODY")"
echo "503 FEATURE_DISABLED"

step "enable $FLAG from the console"
console_ok "the console's enable" "$(toggle enable)"

step "within 15 s the route answers 200 again"
code=""
for _ in $(seq 1 15); do
  code=$(call_route)
  [ "$code" = "200" ] && break
  sleep 1
done
[ "$code" = "200" ] || die "the route still answers $code 15 s after the flag went on: $(cat "$BODY")"
echo "200"

echo "SMOKE OK"
