#!/usr/bin/env bash
# Proof harness for the tenant registry (skills/elioo-java-style/platform/tenant-registry/, GUIDE §18).
#
# Copies the project into build/tenant-registry/, adds the Gradle wrapper (generated once into
# build/.wrapper-cache, as build-sample.sh does) and runs ./gradlew build there, so the source tree
# never holds build output or the wrapper. Plan 1's tenancy schema folder (the four event JSON Schemas,
# skills/elioo-java-style/kit/common/tenancy/src/test/resources/tenancy/) is copied into the copy's integrationTest
# resources too, with plan 1's bootstrap.sql and provision-tenant.sql.
#
# Usage: bash scripts/build-tenant-registry.sh
#   (no flag)   ./gradlew build in the copy; log in build/tenant-registry-logs/build.log. Prints
#               "ok   tenant-registry build" with the unit and integration test counts and the files Checkstyle checked.
# Exit 0 on success; otherwise "FAIL tenant-registry: <reason>" and the log path, exit 1; usage errors exit 2.
#
# BSD/macOS compatible; needs Java 25, Docker (Testcontainers), rsync, jq and bash (the Keycloak overlay runs in
# the integration tests) and a Gradle 9 distribution under ~/.gradle/wrapper/dists (used once, to generate the wrapper).

set -u -o pipefail
cd "$(dirname "$0")/.." || exit 2
REPO=$PWD
SRC=$REPO/skills/elioo-java-style/platform/tenant-registry
SCHEMAS=$REPO/skills/elioo-java-style/kit/common/tenancy/src/test/resources/tenancy
BOOTSTRAP_SQL=$REPO/skills/elioo-java-style/kit/common/tenancy/src/main/resources/db/tenancy/bootstrap.sql
PROVISION_SQL=$SCHEMAS/provision-tenant.sql
OUT=$REPO/build/tenant-registry
LOGS=$REPO/build/tenant-registry-logs
LOG=$LOGS/build.log
WRAPPER_CACHE=$REPO/build/.wrapper-cache
GRADLE_VERSION=9.9.2

[ $# -eq 0 ] || { echo "usage: $0" >&2; exit 2; }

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

count() {
  local files
  files=$(find "build/test-results/$1" -name 'TEST-*.xml' 2>/dev/null)
  [ -n "$files" ] || { echo 0; return; }
  # shellcheck disable=SC2086 # one path per word; none holds a space
  cat $files | grep -o '<testsuite [^>]*>' | grep -o ' tests="[0-9]*"' | grep -o '[0-9]*' | paste -sd+ - | bc
}
unit=$(count test)
integration=$(count integrationTest)
[ "${unit:-0}" -gt 0 ] || fail "no unit test ran"
[ "${integration:-0}" -gt 0 ] || fail "no integration test ran"

echo "ok   tenant-registry build (unit tests $unit, integration tests $integration, Checkstyle checked $checked files)"
