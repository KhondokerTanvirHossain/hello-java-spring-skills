#!/usr/bin/env bash
# Proof harness for the tenant registry (skills/elioo-java-style/platform/tenant-registry/, GUIDE §18).
#
# Copies the project into build/tenant-registry/, adds the Gradle wrapper (generated once into
# build/.wrapper-cache, as build-sample.sh does) and runs ./gradlew build there, so the source tree
# never holds build output or the wrapper. Plan 1's tenancy schema folder (the four event JSON Schemas,
# skills/elioo-java-style/kit/common/tenancy/src/test/resources/tenancy/) is copied into the copy's integrationTest
# resources too, with plan 1's bootstrap.sql and provision-tenant.sql.
#
# Usage: bash scripts/build-tenant-registry.sh [--image [TAG] | --up]
#   (no flag)   ./gradlew build in the copy; log in build/tenant-registry-logs/build.log. Prints
#               "ok   tenant-registry build" with the unit and integration test counts and the files Checkstyle checked.
#   --image [TAG]  only the image, from the copy (no tests), tagged TAG (default elioo-tenant-registry:local). It holds the
#               service, the Keycloak overlay, kcadm.sh and jq. Log in build/tenant-registry-logs/image.log. Prints
#               "ok   tenant-registry image TAG". Plan 3's smoke builds its registry image this way.
#   --up        builds the image under the smoke tag elioo-tenant-registry-smoke:smoke, then runs tests/tenant-registry/up.sh:
#               the copy's compose.yml (registry, its database, a context database, Kafka with the four platform.tenant*
#               topics, Keycloak) in compose project elioo-tenant-registry-smoke, removed again at the end with its volumes
#               (the image stays; SMOKE_RM_IMAGES=1 removes it). Log in build/tenant-registry-logs/up.log. Prints
#               "ok   tenant-registry --up".
# Exit 0 on success; otherwise "FAIL tenant-registry: <reason>" and the log path, exit 1; usage errors exit 2.
#
# BSD/macOS compatible; needs Java 25, Docker (Testcontainers; Compose 2.24 or later for --up), rsync, jq and bash (the
# Keycloak overlay runs in the integration tests), curl, python3 and openssl (--up) and a Gradle 9 distribution under
# ~/.gradle/wrapper/dists (used once, to generate the wrapper).

set -u -o pipefail
cd "$(dirname "$0")/.." || exit 2
REPO=$PWD
SRC=$REPO/skills/elioo-java-style/platform/tenant-registry
SCHEMAS=$REPO/skills/elioo-java-style/kit/common/tenancy/src/test/resources/tenancy
BOOTSTRAP_SQL=$REPO/skills/elioo-java-style/kit/common/tenancy/src/main/resources/db/tenancy/bootstrap.sql
PROVISION_SQL=$SCHEMAS/provision-tenant.sql
TOPICS=$REPO/skills/elioo-java-style/platform/kafka/strimzi/topics
KAFKA_COMPOSE=$REPO/skills/elioo-java-style/platform/kafka/compose
OUT=$REPO/build/tenant-registry
LOGS=$REPO/build/tenant-registry-logs
WRAPPER_CACHE=$REPO/build/.wrapper-cache
GRADLE_VERSION=9.9.2
SMOKE_RM_IMAGES=${SMOKE_RM_IMAGES:-0}

usage() { echo "usage: $0 [--image [TAG] | --up]" >&2; exit 2; }
UP=0
IMAGE_ONLY=0
IMAGE_TAG=elioo-tenant-registry:local
while [ $# -gt 0 ]; do
  case $1 in
    --up) UP=1; shift ;;
    --image)
      IMAGE_ONLY=1; shift
      if [ $# -gt 0 ] && [ "${1#--}" = "$1" ]; then IMAGE_TAG=$1; shift; fi ;;
    *) usage ;;
  esac
done
[ "$UP" = 0 ] || [ "$IMAGE_ONLY" = 0 ] || usage
if [ "$UP" = 1 ]; then LOG=$LOGS/up.log; elif [ "$IMAGE_ONLY" = 1 ]; then LOG=$LOGS/image.log; else LOG=$LOGS/build.log; fi

mkdir -p "$LOGS"
: > "$LOG"
fail() { echo "FAIL tenant-registry: $1"; echo "      log: $LOG"; exit 1; }

[ -d "$SRC" ] || fail "no $SRC"
[ -d "$SCHEMAS" ] || fail "no tenancy schemas"
[ -f "$BOOTSTRAP_SQL" ] && [ -f "$PROVISION_SQL" ] || fail "no tenancy SQL"
command -v jq >/dev/null 2>&1 || fail "jq is not installed (the overlay needs it)"
command -v bash >/dev/null 2>&1 || fail "bash is not installed (the overlay needs it)"

# --- lay out the project ---------------------------------------------------------------------
rm -rf "$OUT"
mkdir -p "$OUT"
rsync -a --exclude build/ --exclude .gradle/ --exclude .DS_Store "$SRC/" "$OUT/" || fail "could not copy the project"
mkdir -p "$OUT/src/integrationTest/resources/tenancy"
rsync -a --exclude .DS_Store "$SCHEMAS/" "$OUT/src/integrationTest/resources/tenancy/" || fail "could not copy the tenancy schemas"
# Plan 1's database bootstrap and its provisioning reference: the database tests run the first and compare the
# registry's DatabaseProvisioner with the second.
cp "$BOOTSTRAP_SQL" "$PROVISION_SQL" "$OUT/src/integrationTest/resources/tenancy/" || fail "no tenancy SQL"
# What compose.yml mounts from the copy's compose/ (the source tree does not hold them, so nothing drifts from plan 1 or
# the Kafka folder): plan 1's bootstrap.sql rendered for the service "appointment", the four platform.tenant* topic
# definitions, and the two scripts that render and create topics.
mkdir -p "$OUT/compose/topics"
sed 's/{{service}}/appointment/g' "$BOOTSTRAP_SQL" > "$OUT/compose/bootstrap-appointment.sql" || fail "could not render bootstrap.sql"
cp "$TOPICS"/platform.tenant*.yaml "$OUT/compose/topics/" || fail "no platform.tenant* topic definitions"
cp "$KAFKA_COMPOSE/render-topics.sh" "$KAFKA_COMPOSE/create-topics.sh" "$OUT/compose/" || fail "no topic scripts"

# --- wrapper ---------------------------------------------------------------------------------
if [ ! -x "$WRAPPER_CACHE/gradlew" ]; then
  G=$(ls -d "$HOME"/.gradle/wrapper/dists/gradle-9*/*/gradle-9*/bin/gradle 2>/dev/null | tail -1)
  [ -n "$G" ] || fail "no Gradle 9 distribution under ~/.gradle/wrapper/dists to generate the wrapper"
  rm -rf "$WRAPPER_CACHE"; mkdir -p "$WRAPPER_CACHE"
  echo "rootProject.name = 'wrapper'" > "$WRAPPER_CACHE/settings.gradle"
  (cd "$WRAPPER_CACHE" && "$G" wrapper --gradle-version "$GRADLE_VERSION" --no-daemon -q) >>"$LOG" 2>&1 \
    || fail "gradle wrapper generation failed"
fi
cp "$WRAPPER_CACHE/gradlew" "$WRAPPER_CACHE/gradlew.bat" "$OUT/"
mkdir -p "$OUT/gradle/wrapper"
cp "$WRAPPER_CACHE/gradle/wrapper/gradle-wrapper.jar" "$OUT/gradle/wrapper/"
cp "$WRAPPER_CACHE/gradle/wrapper/gradle-wrapper.properties" "$OUT/gradle/wrapper/"

# --- --image: the image alone ------------------------------------------------------------------
if [ "$IMAGE_ONLY" = 1 ]; then
  free=$(df -Pk "$REPO" | awk 'NR == 2 { print int($4 / 1048576) }')
  [ "${free:-0}" -ge 5 ] || fail "under 5 GB free: not building the image"
  docker build -t "$IMAGE_TAG" "$OUT" >>"$LOG" 2>&1 || fail "the registry image did not build"
  echo "ok   tenant-registry image $IMAGE_TAG"
  exit 0
fi

# --- --up: the image, then the smoke ------------------------------------------------------------
if [ "$UP" = 1 ]; then
  SMOKE_PROJECT=elioo-tenant-registry-smoke
  SMOKE_IMAGE=elioo-tenant-registry-smoke:smoke
  free=$(df -Pk "$REPO" | awk 'NR == 2 { print int($4 / 1048576) }')
  [ "${free:-0}" -ge 5 ] || fail "under 5 GB free: not building the image"
  docker build -t "$SMOKE_IMAGE" "$OUT" >>"$LOG" 2>&1 || fail "the registry image did not build"
  free=$(df -Pk "$REPO" | awk 'NR == 2 { print int($4 / 1048576) }')
  [ "${free:-0}" -ge 5 ] || fail "under 5 GB free: not running the smoke"
  REGISTRY_IMAGE=$SMOKE_IMAGE REGISTRY_COMPOSE=$OUT/compose.yml SMOKE_PROJECT=$SMOKE_PROJECT \
    bash "$REPO/tests/tenant-registry/up.sh" >>"$LOG" 2>&1
  code=$?
  # Whatever the smoke did, nothing of it stays: its own cleanup ran, and this is the second line of defence.
  docker compose -p "$SMOKE_PROJECT" -f "$OUT/compose.yml" down -v --remove-orphans >>"$LOG" 2>&1 || true
  if [ "$SMOKE_RM_IMAGES" = 1 ]; then docker rmi "$SMOKE_IMAGE" >>"$LOG" 2>&1 || true; fi
  if [ "$code" -ne 0 ]; then
    grep -E '^(== |FAIL)' "$LOG" | tail -5
    fail "the smoke failed"
  fi
  echo "ok   tenant-registry --up"
  exit 0
fi

# --- build -----------------------------------------------------------------------------------
free=$(df -Pk "$REPO" | awk 'NR == 2 { print int($4 / 1048576) }')
[ "${free:-0}" -ge 5 ] || fail "under 5 GB free: not running Testcontainers"
cd "$OUT" || exit 2
./gradlew build --console=plain >>"$LOG" 2>&1 || {
  grep -nE 'FAILED|error:|What went wrong' "$LOG" | head -15
  fail "build failed"
}

# A green build whose Checkstyle checked nothing is green for the wrong reason.
checked=$(grep -ho '<file name=' build/reports/checkstyle/main.xml 2>/dev/null | wc -l | tr -d ' ')
[ "${checked:-0}" -gt 0 ] || fail "Checkstyle checked no source file"

# count <suite dir> [attribute]: the sum of tests="" (or of skipped="") over a suite's JUnit reports.
count() {
  local files
  files=$(find "build/test-results/$1" -name 'TEST-*.xml' 2>/dev/null)
  [ -n "$files" ] || { echo 0; return; }
  # shellcheck disable=SC2086 # one path per word; none holds a space
  cat $files | grep -o '<testsuite [^>]*>' | grep -o " ${2:-tests}=\"[0-9]*\"" | grep -o '[0-9]*' | paste -sd+ - | bc
}
unit=$(count test)
integration=$(count integrationTest)
[ "${unit:-0}" -gt 0 ] || fail "no unit test ran"
[ "${integration:-0}" -gt 0 ] || fail "no integration test ran"
# A test that was skipped (@Disabled, a failed assumption) proved nothing.
skipped_unit=$(count test skipped)
skipped_integration=$(count integrationTest skipped)
skipped=$(( ${skipped_unit:-0} + ${skipped_integration:-0} ))
[ "$skipped" -eq 0 ] || fail "$skipped test(s) skipped"

echo "ok   tenant-registry build (unit tests $unit, integration tests $integration, Checkstyle checked $checked files)"
