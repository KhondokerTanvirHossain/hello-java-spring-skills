#!/usr/bin/env bash
# Proof harness for the audit service (skills/elioo-java-style/platform/audit/, GUIDE §17).
#
# Copies the project into build/audit/, adds the Gradle wrapper (generated once into
# build/.wrapper-cache, as build-sample.sh does) and runs ./gradlew build there, so the source tree
# never holds build output or the wrapper.
#
# Usage: bash scripts/build-audit.sh
#   (no flag)   ./gradlew build in the copy; log in build/audit-logs/build.log
# Prints "ok   audit build" with the unit and integration test counts and the files Checkstyle
# checked. Exit 0 on success; otherwise "FAIL audit: <reason>" and the log path, exit 1; usage errors
# exit 2.
#
# BSD/macOS compatible; needs Java 25, Docker (Testcontainers), rsync and a Gradle 9 distribution
# under ~/.gradle/wrapper/dists (used once, to generate the wrapper).

set -u -o pipefail
cd "$(dirname "$0")/.." || exit 2
REPO=$PWD
SRC=$REPO/skills/elioo-java-style/platform/audit
OUT=$REPO/build/audit
LOGS=$REPO/build/audit-logs
LOG=$LOGS/build.log
WRAPPER_CACHE=$REPO/build/.wrapper-cache
GRADLE_VERSION=9.9.2

[ $# -eq 0 ] || { echo "usage: $0" >&2; exit 2; }

mkdir -p "$LOGS"
: > "$LOG"
fail() { echo "FAIL audit: $1"; echo "      log: $LOG"; exit 1; }

[ -d "$SRC" ] || fail "no $SRC"

# --- lay out the project ---------------------------------------------------------------------
rm -rf "$OUT"
mkdir -p "$OUT"
rsync -a --exclude build/ --exclude .gradle/ --exclude .DS_Store "$SRC/" "$OUT/" || fail "could not copy the project"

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

echo "ok   audit build (unit tests $unit, integration tests $integration, Checkstyle checked $checked files)"
