#!/usr/bin/env bash
# Smoke test for the flags server (build-flags-server.sh --up): the image, the compose stack, the
# bootstrap sign-in and forced password change, a registration, the read API, the console's own
# toggle and its audit row, and the origin check.
# Usage: bash tests/flags-server/up.sh <project dir (with Dockerfile and docker-compose.yml)>
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
cd "$1"

export IMAGE=elioo-flags-server:local
export FLAGS_DB_PORT=${FLAGS_DB_PORT:-55436} FLAGS_APP_PORT=${FLAGS_APP_PORT:-58086}
PROJECT=elioo-flags-smoke
BASE=http://localhost:$FLAGS_APP_PORT
READ_TOKEN=local-read-token-0123456789-abcdefghijkl
REGISTER_TOKEN=local-register-token-0123456789-abcdefgh
TEMP_PASSWORD=Temporary-Pass-1
NEW_PASSWORD=Smoke-Admin-Pass-2
JAR=$(mktemp)
BODY=$(mktemp)
compose() { docker compose -p "$PROJECT" --profile app "$@"; }
# shellcheck source=tests/lib/health.sh
. "$HERE/../lib/health.sh"
down() { compose down -v --remove-orphans >/dev/null 2>&1 || true; }
cleanup() {
  down
  rm -f "$JAR" "$BODY"
}
trap cleanup EXIT
step() { echo "== $*"; }
die() { echo "FAIL: $*"; compose logs --tail 60 flags-server 2>/dev/null || true; exit 1; }
# The _csrf token of a page fetched with the cookie jar.
csrf_of() { sed -nE 's/.*name="_csrf"[[:space:]]+value="([^"]+)".*/\1/p' | head -1; }
# enable=<true|false> of one uid in the group's answer.
enable_of() {
  curl -s -H "Authorization: Bearer $READ_TOKEN" "$BASE/ff4j/store/groups/smoke" \
    | python3 -c 'import json,sys; uid=sys.argv[1]; print(next(str(f["enable"]).lower() for f in json.load(sys.stdin) if f["uid"]==uid))' "$1"
}
RELEASED='route.GET./smoke/released'
UNRELEASED='route.GET./smoke/unreleased'
REGISTRATION='{"service":"smoke","routes":[{"flag":"route.GET./smoke/released","released":true},{"flag":"route.GET./smoke/unreleased","released":false}],"switches":[{"name":"smoke.mode","variants":["fast","safe"],"default":"safe"}]}'
register() {
  curl -s -X POST "$BASE/flags/registrations" -H "Authorization: Bearer $REGISTER_TOKEN" \
    -H 'Content-Type: application/json' -d "$REGISTRATION"
}
# The console's toggle of the released route: toggle <enable|disable> [extra curl args...].
# Prints "<status> <redirect target>" (000: no answer).
toggle() {
  local op=$1; shift
  curl -s -o /dev/null -w '%{http_code} %{redirect_url}' -b "$JAR" -c "$JAR" -G "$BASE/ff4j-console/features" \
    --data-urlencode "op=$op" --data-urlencode "uid=$RELEASED" "$@" || true
}
# Dies unless a toggle answer ($2) is a 2xx, or a 3xx with a non-empty Location whose path is not /login; 000 fails.
toggle_ok() {
  local code=${2%% *} location=${2#* } path
  case $code in
    2??) ;;
    3??)
      [ "$code" != "$2" ] && [ -n "$location" ] || die "$1 answered $code with no Location"
      path=${location#*://}; path=/${path#*/}; path=${path%%[?#]*}
      [ "$path" != "/login" ] || die "$1 redirected to sign-in ($location)"
      ;;
    *) die "$1 answered $code" ;;
  esac
}

step "image runs as uid 10001"
uid=$(docker run --rm --entrypoint id "$IMAGE" -u)
[ "$uid" = "10001" ] || die "the image runs as uid $uid, not 10001"
echo "uid=$uid"

step "stack"
down
compose up -d --no-build
health=""
for _ in $(seq 1 90); do
  health=$(curl -s "$BASE/actuator/health" || true)
  if health_up <<<"$health"; then break; fi
  sleep 2
done
health_up <<<"$health" && echo "health=UP" || die "health never UP: ${health:-none}"

step "sign in as the bootstrap admin, then change the temporary password"
token=$(curl -s -c "$JAR" "$BASE/login" | csrf_of)
[ -n "$token" ] || die "no CSRF token on /login"
code=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" -c "$JAR" "$BASE/login" \
  --data-urlencode "username=admin" --data-urlencode "password=$TEMP_PASSWORD" --data-urlencode "_csrf=$token")
[ "$code" = "302" ] || die "sign-in answered $code"
token=$(curl -s -b "$JAR" -c "$JAR" "$BASE/account/password" | csrf_of)
[ -n "$token" ] || die "no CSRF token on /account/password"
code=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" -c "$JAR" "$BASE/account/password" \
  --data-urlencode "current=$TEMP_PASSWORD" --data-urlencode "password=$NEW_PASSWORD" \
  --data-urlencode "confirm=$NEW_PASSWORD" --data-urlencode "_csrf=$token")
[ "$code" = "302" ] || die "the password change answered $code"
code=$(curl -s -o /dev/null -w '%{http_code}' -b "$JAR" -c "$JAR" "$BASE/audit")
[ "$code" = "200" ] || die "/audit answered $code after the password change"

step "register service smoke: a released route, an unreleased route and a switch"
answer=$(register)
[ "$answer" = '{"created":3,"released":0,"unchanged":0}' ] || die "registration answered: $answer"
echo "$answer"

step "read API: the released route is on, the unreleased off, the switch is a property"
[ "$(enable_of "$RELEASED")" = true ] || die "$RELEASED is not on"
[ "$(enable_of "$UNRELEASED")" = false ] || die "$UNRELEASED is not off"
curl -s -H "Authorization: Bearer $READ_TOKEN" "$BASE/ff4j/propertyStore/properties" | grep -q '"smoke.mode"' \
  || die "the property smoke.mode is missing"
# The kit asks with ?service=<its name> (F96): only that service's share answers.
own=$(curl -s -H "Authorization: Bearer $READ_TOKEN" "$BASE/ff4j/propertyStore/properties?service=smoke")
grep -q '"smoke.mode"' <<<"$own" || die "the property smoke.mode is missing from ?service=smoke"
other=$(curl -s -H "Authorization: Bearer $READ_TOKEN" "$BASE/ff4j/propertyStore/properties?service=nosuchservice")
[ "$other" = "[]" ] || die "?service=nosuchservice answered more than []: $(head -c 300 <<<"$other")"

step "console toggle disables the released route, and the read API shows it off"
toggle_ok "the console toggle" "$(toggle disable)"
[ "$(enable_of "$RELEASED")" = false ] || die "$RELEASED is still on"

step "the console enables it again, then the same-origin toggle (Origin header) disables it"
toggle_ok "the console enable" "$(toggle enable)"
[ "$(enable_of "$RELEASED")" = true ] || die "$RELEASED is still off after the enable"
toggle_ok "the same-origin toggle with an Origin header" "$(toggle disable -H "Origin: $BASE")"
[ "$(enable_of "$RELEASED")" = false ] || die "$RELEASED is still on after the same-origin toggle"

step "audit page lists DISABLE by the admin"
curl -s -b "$JAR" "$BASE/audit?target=smoke" -o "$BODY"
grep -q 'DISABLE' "$BODY" || die "no DISABLE row on /audit"
grep -q '>admin<' "$BODY" || die "the DISABLE row is not by admin"

step "a cross-origin toggle is refused"
code=$(curl -s -o "$BODY" -w '%{http_code}' -b "$JAR" -c "$JAR" -G "$BASE/ff4j-console/features" \
  --data-urlencode "op=enable" --data-urlencode "uid=$RELEASED" -H 'Origin: https://other.example' || true)
[ "$code" = "403" ] || die "the cross-origin toggle answered $code, not 403: $(head -c 300 "$BODY" | tr '\n' ' ')"
[ "$(enable_of "$RELEASED")" = false ] || die "the refused cross-origin toggle still turned $RELEASED on"

step "a second registration creates nothing"
answer=$(register)
case $answer in '{"created":0,'*) echo "$answer" ;; *) die "second registration answered: $answer" ;; esac

echo "SMOKE OK"
