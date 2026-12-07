#!/usr/bin/env bash
# Proof harness for the flags server (P47): skills/elioo-java-style/platform/flags-server.
#
# Copies the server to build/flags-server/ (fresh) and builds it, as a platform repository would.
#
# Usage: bash scripts/build-flags-server.sh [--up | --demo <dir> | --image [TAG]]
#   (no flag)    ./gradlew build: unit and integration tests, Checkstyle, Spotless, JaCoCo
#   --image [TAG]  only the image, from the laid-out copy (no tests), tagged TAG (default
#                elioo-flags-server:local, the tag the demos run); for scripts/build-demo-images.sh
#   --up         builds, then the image, and runs the compose smoke test (tests/flags-server/up.sh)
#   --demo DIR   builds, then the image, and runs the demo in DIR against the server in compose
#                (tests/flags-server/demo-up.sh): it registers, and a route goes off and on
# Logs: build/flags-server-logs/<mode>.log (--demo: <demo directory name>.log, so demo and demo-servlet keep their own).
# Exit 0 on success ("ok   flags-server <mode> ..."); otherwise "FAIL flags-server: <reason>" and
# the log path, exit 1; usage errors exit 2.
#
# BSD/macOS compatible; needs Java 25, Docker and a Gradle 9 distribution under
# ~/.gradle/wrapper/dists (used once, to generate the wrapper, shared with build-sample.sh).

set -u
cd "$(dirname "$0")/.." || exit 2
REPO=$PWD
SRC=$REPO/skills/elioo-java-style/platform/flags-server
OUT=$REPO/build/flags-server
LOGS=$REPO/build/flags-server-logs
WRAPPER_CACHE=$REPO/build/.wrapper-cache
GRADLE_VERSION=9.9.2

MODE=build
DEMO=""
IMAGE_TAG=elioo-flags-server:local
usage() { echo "usage: $0 [--up | --demo <dir> | --image [TAG]]" >&2; exit 2; }
set_mode() { [ "$MODE" = build ] || usage; MODE=$1; }
while [ $# -gt 0 ]; do
  case $1 in
    --up) set_mode up; shift ;;
    --demo) set_mode demo; [ $# -ge 2 ] && [ -n "$2" ] || usage; DEMO=$2; shift 2 ;;
    --image)
      set_mode image; shift
      if [ $# -gt 0 ] && [ "${1#--}" = "$1" ]; then IMAGE_TAG=$1; shift; fi ;;
    *) usage ;;
  esac
done

mkdir -p "$LOGS"
LOG=$LOGS/$MODE.log
[ "$MODE" = demo ] && LOG=$LOGS/$(basename "$DEMO").log
: > "$LOG"
fail() { echo "FAIL flags-server: $1"; echo "      log: $LOG"; exit 1; }

[ -d "$SRC" ] || fail "no $SRC"
if [ "$MODE" = demo ]; then
  case $DEMO in /*) ;; *) DEMO=$REPO/$DEMO ;; esac
  [ -f "$DEMO/docker-compose.yml" ] || fail "no docker-compose.yml in $DEMO"
fi

# --- lay out the project (no build output, no Finder litter) ---------------------------
rm -rf "$OUT"
mkdir -p "$OUT"
cp -R "$SRC/." "$OUT/" || fail "could not copy $SRC"
rm -rf "$OUT/build" "$OUT/.gradle"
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

# --- --image: the image alone, from the laid-out copy ------------------------------------------------
if [ "$MODE" = image ]; then
  free=$(df -Pk "$REPO" | awk 'NR == 2 { print int($4 / 1048576) }')
  [ "${free:-0}" -ge 5 ] || fail "under 5 GB free: not building the image"
  docker build -t "$IMAGE_TAG" "$OUT" >>"$LOG" 2>&1 || fail "docker build failed"
  echo "ok   flags-server image $IMAGE_TAG"
  exit 0
fi

# --- build ---------------------------------------------------------------------------------
cd "$OUT" || exit 2
./gradlew build --console=plain >>"$LOG" 2>&1 || {
  grep -nE 'FAILED|error:|What went wrong' "$LOG" | head -15
  fail "build failed"
}
# A green build whose Checkstyle checked nothing is green for the wrong reason.
checked=$(grep -ho '<file name=' build/reports/checkstyle/main.xml 2>/dev/null | wc -l | tr -d ' ')
[ "${checked:-0}" -gt 0 ] || fail "Checkstyle checked no source file"
# Every test both suites ran, from their JUnit reports; none may be skipped.
tests=$(cat build/test-results/test/*.xml build/test-results/integrationTest/*.xml 2>/dev/null \
  | sed -nE 's/^<testsuite [^>]*tests="([0-9]+)" skipped="([0-9]+)".*/\1 \2/p' \
  | awk '{ t += $1; s += $2 } END { print t + 0, s + 0 }')
total=${tests% *}
skipped=${tests#* }
[ "$total" -gt 0 ] || fail "no test ran"
[ "$skipped" -eq 0 ] || fail "$skipped test(s) skipped"
echo "ok   flags-server build ($total tests)"

# --- image, then the compose smoke test (--up) or the demo's (--demo) --------------------
[ "$MODE" = build ] && exit 0
cd "$REPO" || exit 2
docker build -t elioo-flags-server:local "$OUT" >>"$LOG" 2>&1 || fail "docker build failed"
if [ "$MODE" = up ]; then
  bash tests/flags-server/up.sh "$OUT" >>"$LOG" 2>&1 || {
    tail -15 "$LOG"
    fail "smoke test failed"
  }
  echo "ok   flags-server --up"
else
  bash tests/flags-server/demo-up.sh "$DEMO" >>"$LOG" 2>&1 || {
    tail -15 "$LOG"
    fail "demo smoke test failed"
  }
  echo "ok   flags-server --demo ${DEMO#"$REPO"/}"
fi
