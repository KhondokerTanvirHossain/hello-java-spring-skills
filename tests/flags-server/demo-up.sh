#!/usr/bin/env bash
# Smoke test for a demo against the flags server (build-flags-server.sh --demo <dir>): the demo's
# image and compose stack with the flags server, the demo's registration of its route flags, and a
# route switched off and on again from the console, as a person would.
# Usage: bash tests/flags-server/demo-up.sh <demo dir (with Dockerfile and docker-compose.yml)>
# Needs the flags server's image, elioo-flags-server:local (build-flags-server.sh builds it).
# Every HTTP call tolerates a transport error (curl's code 000), so a wait retries it and a check
# names it in its FAIL line.
set -euo pipefail
[ $# -eq 1 ] && [ -f "$1/Dockerfile" ] && [ -f "$1/docker-compose.yml" ] || {
  echo "usage: $0 <demo dir (with Dockerfile and docker-compose.yml)>" >&2
  exit 2
}
cd "$1"

export IMAGE=${IMAGE:-elioo-demo-appointment:flags-smoke}
export FLAGS_SERVER_IMAGE=${FLAGS_SERVER_IMAGE:-elioo-flags-server:local}
# Host ports: apart from the sample smoke's (elioo-sample-smoke) and the server smoke's
# (elioo-flags-smoke), so the three can run at once; each can be moved from the environment.
export POSTGRES_PORT=${POSTGRES_PORT:-55443} AUTH_PORT=${AUTH_PORT:-58093} APP_PORT=${APP_PORT:-58083}
export FLAGS_DB_PORT=${FLAGS_DB_PORT:-55446} FLAGS_PORT=${FLAGS_PORT:-58096}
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
compose() { docker compose -p "$PROJECT" --profile app "$@"; }
down() { compose down -v --remove-orphans >/dev/null 2>&1 || true; }
cleanup() {
  down
  # The image this run built (about 450 MB); FLAGS_SMOKE_KEEP_IMAGE=1 keeps it.
  [ "${FLAGS_SMOKE_KEEP_IMAGE:-0}" = 1 ] || docker image rm -f "$IMAGE" >/dev/null 2>&1 || true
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
# Waits up to $1 seconds for a URL's health to be UP.
wait_up() {
  local health="" _
  for _ in $(seq 1 "$1"); do
    health=$(curl -s "$2/actuator/health" || true)
    case $health in *'"UP"'*) echo "$2 health=UP"; return 0 ;; esac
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
echo "$IMAGE"

step "stack: the demo, its database, issuer and Kafka, the flags server and its database"
down
# Only these two and what they depend on (their database, issuer, Kafka for the outbox): the messaging
# side's reporting service shares the profile, and its image is not built here.
compose up -d --no-build appointment flags-server || die "compose up failed"
wait_up 180 "$FLAGS"
wait_up 180 "$APP"

step "a PATIENT token from the mock issuer (issuer as the service sees it: http://mock-auth:8080/default)"
token=$(curl -s -H "Host: mock-auth:8080" -X POST "localhost:$AUTH_PORT/default/token" \
  -d grant_type=client_credentials -d client_id=smoke-patient -d client_secret=any -d role=PATIENT \
  | python3 -c 'import json,sys; print(json.load(sys.stdin)["access_token"])' 2>/dev/null || true)
[ -n "$token" ] || die "no token from the mock issuer"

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
