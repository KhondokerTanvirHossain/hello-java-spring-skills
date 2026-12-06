#!/usr/bin/env bash
# Proof harness for the gateway (P49): skills/elioo-java-style/platform/gateway.
#
# Checks the gateway's kit copies for drift, copies the gateway to build/gateway/ (fresh) and
# builds it, as a platform repository would.
#
# Usage: bash scripts/build-gateway.sh [--tests <pattern>]... [--up [--demo reactive|servlet]]
#   (no flag)        ./gradlew build: unit and integration tests, Checkstyle, Spotless, JaCoCo
#   --tests PATTERN  only the tests matching PATTERN, in both suites (repeat the flag for more);
#                    the pattern is given to each suite's task, as Gradle binds --tests per task
#   --up             builds, then the image and the full demo topology with its smoke test
#                    (added with the demo task; until then it is refused)
#   --demo reactive|servlet  which demo stack --up runs (default reactive)
# Logs: build/gateway-logs/<mode>.log.
# Exit 0 on success ("ok   gateway <mode> ..."); otherwise "FAIL gateway: <reason>" and the log
# path, exit 1; usage errors exit 2.
#
# BSD/macOS compatible; needs Java 25, Docker and a Gradle 9 distribution under
# ~/.gradle/wrapper/dists (used once, to generate the wrapper, shared with build-sample.sh).

set -u
cd "$(dirname "$0")/.." || exit 2
REPO=$PWD
SRC=$REPO/skills/elioo-java-style/platform/gateway
OUT=$REPO/build/gateway
LOGS=$REPO/build/gateway-logs
WRAPPER_CACHE=$REPO/build/.wrapper-cache
GRADLE_VERSION=9.9.2

MODE=build
UP=0
DEMO=reactive
PATTERNS=()
usage() { echo "usage: $0 [--tests <pattern>]... [--up [--demo reactive|servlet]]" >&2; exit 2; }
while [ $# -gt 0 ]; do
  case $1 in
    --tests) [ $# -ge 2 ] && [ -n "$2" ] || usage; PATTERNS+=("$2"); shift 2 ;;
    --up) UP=1; shift ;;
    --demo) [ $# -ge 2 ] || usage; case $2 in reactive|servlet) DEMO=$2 ;; *) usage ;; esac; shift 2 ;;
    *) usage ;;
  esac
done
[ "$UP" = 1 ] || [ "$DEMO" = reactive ] || usage
if [ "$UP" = 1 ]; then
  [ ${#PATTERNS[@]} -eq 0 ] || usage
  MODE=up
elif [ ${#PATTERNS[@]} -gt 0 ]; then
  MODE=tests
fi

mkdir -p "$LOGS"
LOG=$LOGS/$MODE.log
: > "$LOG"
fail() { echo "FAIL gateway: $1"; echo "      log: $LOG"; exit 1; }

[ -d "$SRC" ] || fail "no $SRC"
[ "$UP" = 0 ] || fail "--up is not built yet"

# --- drift: the gateway's kit copies equal the kit's (one engine: check-skill.sh) --------
if ! bash scripts/check-skill.sh platform_gateway >>"$LOG" 2>&1; then
  first=$(grep -m1 '^FAIL platform: ' "$LOG")
  fail "${first#FAIL platform: }"
fi

# --- lay out the project (no build output, no Finder litter) ---------------------------
rm -rf "$OUT"
mkdir -p "$OUT"
cp -R "$SRC/." "$OUT/" || fail "could not copy $SRC"
rm -rf "$OUT/build" "$OUT/.gradle" "$OUT"/services/*/build
find "$OUT" -name .DS_Store -delete

# --- wrapper -----------------------------------------------------------------------------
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
[ -f "$OUT/gradle/wrapper/gradle-wrapper.properties" ] || cp "$WRAPPER_CACHE/gradle/wrapper/gradle-wrapper.properties" "$OUT/gradle/wrapper/"

# --- build ---------------------------------------------------------------------------------
cd "$OUT" || exit 2
if [ "$MODE" = tests ]; then
  # Gradle binds --tests to the task before it: every pattern follows each of the two tasks.
  ARGS=()
  for task in :services:gateway:test :services:gateway:integrationTest; do
    ARGS+=("$task")
    for p in "${PATTERNS[@]}"; do ARGS+=(--tests "$p"); done
  done
  ./gradlew "${ARGS[@]}" --console=plain >>"$LOG" 2>&1 || {
    grep -nE 'FAILED|error:|What went wrong|No tests found' "$LOG" | head -15
    fail "tests failed"
  }
else
  ./gradlew build --console=plain >>"$LOG" 2>&1 || {
    grep -nE 'FAILED|error:|What went wrong' "$LOG" | head -15
    fail "build failed"
  }
  # A green build whose Checkstyle checked nothing is green for the wrong reason.
  checked=$(grep -ho '<file name=' services/gateway/build/reports/checkstyle/main.xml 2>/dev/null | wc -l | tr -d ' ')
  [ "${checked:-0}" -gt 0 ] || fail "Checkstyle checked no source file"
fi
# Every test both suites ran, from their JUnit reports; none may be skipped.
tests=$(cat services/gateway/build/test-results/test/*.xml services/gateway/build/test-results/integrationTest/*.xml 2>/dev/null \
  | sed -nE 's/^<testsuite [^>]*tests="([0-9]+)" skipped="([0-9]+)".*/\1 \2/p' \
  | awk '{ t += $1; s += $2 } END { print t + 0, s + 0 }')
total=${tests% *}
skipped=${tests#* }
[ "$total" -gt 0 ] || fail "no test ran"
[ "$skipped" -eq 0 ] || fail "$skipped test(s) skipped"
if [ "$MODE" = tests ]; then
  echo "ok   gateway --tests ${PATTERNS[*]} ($total tests)"
else
  echo "ok   gateway build ($total tests)"
fi
