#!/usr/bin/env bash
# Builds the Kafka Connect image of the analytics pipeline (P52): the Strimzi Kafka base, the Debezium
# Postgres and JDBC plugins and the platform's SMT jar (skills/elioo-java-style/platform/analytics/smt/).
#
# Copies the SMT project into build/connect-smt/ with the Gradle wrapper (generated once into
# build/.wrapper-cache, as build-audit.sh does), runs ./gradlew test jar there, stages the jar into a build
# context copy of platform/kafka/connect/ and runs docker build. The source tree never holds build output.
#
# Usage: bash scripts/build-connect-image.sh [--test] [--image TAG]
#   --test       stop after the SMT's unit tests.
#   --image TAG  the image tag (default elioo-kafka-connect:local, the tag platform/kafka/compose.yml runs).
# Log in build/connect-logs/build.log. Prints "ok   connect image <tag>" (or "ok   connect smt tests").
# Exit 0 on success; otherwise "FAIL connect: <reason>" and the log path, exit 1; usage errors exit 2.
#
# BSD/macOS compatible; needs Java 25 (the Gradle toolchain), Docker, rsync and a Gradle 9 distribution under
# ~/.gradle/wrapper/dists (used once, to generate the wrapper). Needs 5 GB free for the image build.

set -u -o pipefail
cd "$(dirname "$0")/.." || exit 2
REPO=$PWD
SRC=$REPO/skills/elioo-java-style/platform/analytics/smt
CONNECT_SRC=$REPO/skills/elioo-java-style/platform/kafka/connect
OUT=$REPO/build/connect-smt
CTX=$REPO/build/connect-image
LOGS=$REPO/build/connect-logs
LOG=$LOGS/build.log
WRAPPER_CACHE=$REPO/build/.wrapper-cache
GRADLE_VERSION=9.9.2

usage() { echo "usage: $0 [--test] [--image TAG]" >&2; exit 2; }
TEST_ONLY=0
TAG=${CONNECT_IMAGE:-elioo-kafka-connect:local}
while [ $# -gt 0 ]; do
  case $1 in
    --test) TEST_ONLY=1; shift ;;
    --image) [ $# -ge 2 ] || usage; TAG=$2; shift 2 ;;
    *) usage ;;
  esac
done

mkdir -p "$LOGS"
: > "$LOG"
fail() { echo "FAIL connect: $1"; echo "      log: $LOG"; exit 1; }

[ -d "$SRC" ] && [ -f "$CONNECT_SRC/Dockerfile" ] || fail "no $SRC or $CONNECT_SRC/Dockerfile"
free=$(df -Pk "$REPO" | awk 'NR == 2 { print int($4 / 1048576) }')
[ "${free:-0}" -ge 5 ] || fail "under 5 GB free: not building"

# --- lay out the SMT project -----------------------------------------------------------------
rm -rf "$OUT"
mkdir -p "$OUT"
rsync -a --exclude build/ --exclude .gradle/ --exclude .DS_Store "$SRC/" "$OUT/" || fail "could not copy the project"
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
cp "$WRAPPER_CACHE/gradle/wrapper/gradle-wrapper.jar" "$WRAPPER_CACHE/gradle/wrapper/gradle-wrapper.properties" "$OUT/gradle/wrapper/"

# --- tests and jar ---------------------------------------------------------------------------
(cd "$OUT" && ./gradlew test jar --console=plain) >>"$LOG" 2>&1 || {
  grep -nE 'FAILED|error:|What went wrong' "$LOG" | head -15
  fail "the SMT tests or the jar failed"
}
# count [attribute]: the sum of tests="" (or of skipped="") over the JUnit reports (the same construct as build-audit.sh).
count() {
  local files
  files=$(find "$OUT/build/test-results/test" -name 'TEST-*.xml' 2>/dev/null)
  [ -n "$files" ] || { echo 0; return; }
  # shellcheck disable=SC2086 # one path per word; none holds a space
  cat $files | grep -o '<testsuite [^>]*>' | grep -o " ${1:-tests}=\"[0-9]*\"" | grep -o '[0-9]*' | paste -sd+ - | bc
}
total=$(count)
[ "${total:-0}" -gt 0 ] || fail "no SMT test ran"
# A test that was skipped (@Disabled, a failed assumption) proved nothing.
skipped=$(count skipped)
[ "${skipped:-0}" -eq 0 ] || fail "$skipped SMT test(s) skipped"
JAR=$OUT/build/libs/elioo-analytics-smt.jar
[ -f "$JAR" ] || fail "no $JAR"
if [ "$TEST_ONLY" = 1 ]; then
  echo "ok   connect smt tests"
  exit 0
fi

# --- the image -------------------------------------------------------------------------------
rm -rf "$CTX"
mkdir -p "$CTX"
cp "$CONNECT_SRC/Dockerfile" "$CTX/"
cp "$JAR" "$CTX/"
docker build -t "$TAG" "$CTX" >>"$LOG" 2>&1 || fail "the Connect image did not build"
echo "ok   connect image $TAG"
