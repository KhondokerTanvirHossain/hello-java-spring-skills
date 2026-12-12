#!/usr/bin/env bash
# Proof harness for the audit service (skills/elioo-java-style/platform/audit/, GUIDE §17).
#
# Copies the project into build/audit/, adds the Gradle wrapper (generated once into
# build/.wrapper-cache, as build-sample.sh does) and runs ./gradlew build there, so the source tree
# never holds build output or the wrapper.
#
# Usage: bash scripts/build-audit.sh [--up [--demo servlet|reactive] | --image [TAG]]
#   --image [TAG]  only the image, from the copy (no tests), tagged TAG (default elioo-audit:local, the tag
#               the demos run); for scripts/build-demo-images.sh. Log in build/audit-logs/image.log.
#   (no flag)   ./gradlew build in the copy; log in build/audit-logs/build.log. Prints "ok   audit build"
#               with the unit and integration test counts and the files Checkstyle checked.
#   --up        builds the audit image from the copy and the demo's appointment image (--demo: servlet,
#               the default, is demo-servlet/; reactive is demo/), then runs tests/audit/up.sh: the demo's own
#               docker-compose.yml (appointment, Keycloak and the audit service, with what they need; the
#               flags server's image is built under a smoke tag) in compose project elioo-audit-smoke,
#               removed again at the end (the flags server's image with it; the other images stay; SMOKE_RM_IMAGES=1 removes them). Log in
#               build/audit-logs/up-<demo>.log. Prints "ok   audit --up (<demo>)".
# Exit 0 on success; otherwise "FAIL audit: <reason>" and the log path, exit 1; usage errors exit 2.
#
# BSD/macOS compatible; needs Java 25, Docker (Testcontainers; Compose 2.24 or later for --up, for the
# demo compose file's extends with !override and !reset), rsync, curl, jq, python3, openssl and a
# Gradle 9 distribution under ~/.gradle/wrapper/dists (used once, to generate the wrapper).

set -u -o pipefail
cd "$(dirname "$0")/.." || exit 2
REPO=$PWD
SRC=$REPO/skills/elioo-java-style/platform/audit
OUT=$REPO/build/audit
LOGS=$REPO/build/audit-logs
WRAPPER_CACHE=$REPO/build/.wrapper-cache
GRADLE_VERSION=9.9.2

usage() { echo "usage: $0 [--up [--demo servlet|reactive] | --image [TAG]]" >&2; exit 2; }
UP=0
IMAGE_ONLY=0
IMAGE_TAG=elioo-audit:local
DEMO=servlet
while [ $# -gt 0 ]; do
  case $1 in
    --up) UP=1; shift ;;
    --demo) [ $# -ge 2 ] || usage; DEMO=$2; DEMO_SET=1; shift 2 ;;
    --image)
      IMAGE_ONLY=1; shift
      if [ $# -gt 0 ] && [ "${1#--}" = "$1" ]; then IMAGE_TAG=$1; shift; fi ;;
    *) usage ;;
  esac
done
[ "${DEMO_SET:-0}" = 0 ] || [ "$UP" = 1 ] || usage
[ "$UP" = 0 ] || [ "$IMAGE_ONLY" = 0 ] || usage
case $DEMO in
  servlet) DEMO_DIR=demo-servlet ;;
  reactive) DEMO_DIR=demo ;;
  *) usage ;;
esac
if [ "$UP" = 1 ]; then LOG=$LOGS/up-$DEMO.log; elif [ "$IMAGE_ONLY" = 1 ]; then LOG=$LOGS/image.log; else LOG=$LOGS/build.log; fi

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

# --- --image: the image alone -------------------------------------------------------------------
if [ "$IMAGE_ONLY" = 1 ]; then
  free=$(df -Pk "$REPO" | awk 'NR == 2 { print int($4 / 1048576) }')
  [ "${free:-0}" -ge 5 ] || fail "under 5 GB free: not building the image"
  docker build -t "$IMAGE_TAG" "$OUT" >>"$LOG" 2>&1 || fail "the audit image did not build"
  echo "ok   audit image $IMAGE_TAG"
  exit 0
fi

# --- --up: the images, then the smoke ------------------------------------------------------------
if [ "$UP" = 1 ]; then
  AUDIT_IMAGE=elioo-audit-smoke-audit:smoke
  IMAGE=elioo-audit-smoke-appointment:$DEMO
  docker build -t "$AUDIT_IMAGE" "$OUT" >>"$LOG" 2>&1 || fail "the audit image did not build"
  docker build -t "$IMAGE" --build-arg SERVICE=appointment "$REPO/$DEMO_DIR" >>"$LOG" 2>&1 \
    || fail "the $DEMO_DIR appointment image did not build"
  AUDIT_SMOKE_DEMO=$DEMO_DIR AUDIT_IMAGE=$AUDIT_IMAGE IMAGE=$IMAGE bash "$REPO/tests/audit/up.sh" >>"$LOG" 2>&1 || {
    grep -E '^(== |FAIL)' "$LOG" | tail -5
    fail "the smoke failed"
  }
  echo "ok   audit --up ($DEMO)"
  exit 0
fi

# --- build -----------------------------------------------------------------------------------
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

echo "ok   audit build (unit tests $unit, integration tests $integration, Checkstyle checked $checked files)"
