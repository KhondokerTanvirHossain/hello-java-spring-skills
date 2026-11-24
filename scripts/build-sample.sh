#!/usr/bin/env bash
# Proof harness for the elioo-java-style kit and templates.
#
# Renders skills/elioo-java-style/kit + templates + tests/sample/fixtures into a real
# multi-module Gradle project under build/sample/ and builds it.
#
# Usage: bash scripts/build-sample.sh [--kit-only | --functional | --violation <rule> | --up]
#   (no flag)        kit + one controller-style slice; ./gradlew build
#   --kit-only       the kit alone, as a new project on day one; ./gradlew build
#   --functional     the slice with the functional router/handler instead of the controller
#   --violation R    the slice plus tests/sample/violations/R; succeeds only when the build
#                    FAILS and its output contains the text in violations/R/EXPECT
#   --up             builds the image and runs the compose smoke test (Task 10)
# Exit 0 on success; otherwise "FAIL sample: <reason>" and the log path, exit 1.
#
# BSD/macOS compatible; needs Java 21, Docker, perl and a Gradle 9 distribution under
# ~/.gradle/wrapper/dists (used once, to generate the wrapper).

set -u
cd "$(dirname "$0")/.." || exit 2
REPO=$PWD
SKILL=$REPO/skills/elioo-java-style
SAMPLE_SRC=$REPO/tests/sample
OUT=$REPO/build/sample
LOGS=$REPO/build/sample-logs
WRAPPER_CACHE=$REPO/build/.wrapper-cache
GRADLE_VERSION=9.9.2

MODE=full
RULE=""
case ${1:-} in
  "") ;;
  --kit-only) MODE=kit-only ;;
  --functional) MODE=functional ;;
  --violation) MODE=violation; RULE=${2:-}; [ -n "$RULE" ] || { echo "usage: $0 --violation <rule>" >&2; exit 2; } ;;
  --up) MODE=up ;;
  *) echo "usage: $0 [--kit-only|--functional|--violation <rule>|--up]" >&2; exit 2 ;;
esac

mkdir -p "$LOGS"
LOG=$LOGS/$MODE${RULE:+-$RULE}.log
: > "$LOG"
fail() { echo "FAIL sample: $1"; echo "      log: $LOG"; exit 1; }

# --- placeholder values ----------------------------------------------------------
# values.env: key=value per line; keys may contain '-' (table-kebab).
KEYS=()
VALS=()
while IFS='=' read -r k v; do
  case $k in ''|\#*) continue ;; esac
  KEYS+=("$k"); VALS+=("$v")
done < "$SAMPLE_SRC/values.env"
val() { local i; for i in "${!KEYS[@]}"; do [ "${KEYS[$i]}" = "$1" ] && { echo "${VALS[$i]}"; return; }; done; echo ""; }

ROOT_PATH=$(val rootPath)
FEATURE=$(val feature)
SERVICE=$(val service)
SVC=$OUT/services/$SERVICE

# Replaces every {{key}} in a string.
render_str() {
  local s=$1 i
  for i in "${!KEYS[@]}"; do s=${s//"{{${KEYS[$i]}}}"/${VALS[$i]}}; done
  printf '%s' "$s"
}

# Copies one file to a destination path, creating directories.
put() { mkdir -p "$(dirname "$2")"; cp "$1" "$2"; }

# --- lay out the project -----------------------------------------------------------
rm -rf "$OUT"
mkdir -p "$OUT"

# Kit, per kit/README.md "What goes where".
put "$SKILL/kit/gradle/settings.gradle"              "$OUT/settings.gradle"
put "$SKILL/kit/gradle/build.gradle"                 "$OUT/build.gradle"
put "$SKILL/kit/gradle/service.build.gradle"         "$SVC/build.gradle"
put "$SKILL/kit/gradle/libs.versions.toml"           "$OUT/gradle/libs.versions.toml"
put "$SKILL/kit/gradle/integration-test-suite.gradle" "$OUT/gradle/integration-test-suite.gradle"
put "$SKILL/kit/gradle/spotless.gradle"              "$OUT/gradle/spotless.gradle"
[ -d "$SKILL/kit/gradle/wrapper" ] && { mkdir -p "$OUT/gradle/wrapper"; cp "$SKILL/kit/gradle/wrapper/"* "$OUT/gradle/wrapper/"; }
cp -R "$SKILL/kit/config" "$OUT/config"
[ -d "$SKILL/kit/.github" ] && cp -R "$SKILL/kit/.github" "$OUT/.github"
for f in Dockerfile docker-compose.yml; do [ -f "$SKILL/kit/$f" ] && put "$SKILL/kit/$f" "$OUT/$f"; done
(cd "$SKILL/kit" && find src -type f) | while IFS= read -r rel; do
  put "$SKILL/kit/$rel" "$SVC/$(render_str "$rel")"
done

MASTER=$SVC/src/main/resources/db/changelog/db.changelog-master.yaml
JAVA_SLICE=$SVC/src/main/java/$ROOT_PATH/$FEATURE

# Templates, per templates/README.md "Files".
if [ "$MODE" != kit-only ]; then
  (cd "$SKILL/templates" && find . -type f ! -name README.md | sed 's|^\./||') | while IFS= read -r rel; do
    src=$SKILL/templates/$rel
    out_rel=$(render_str "$rel")
    case $rel in
      main/adapter/in/controller/*) [ "$MODE" = functional ] && continue; put "$src" "$JAVA_SLICE/${out_rel#main/}" ;;
      main/*)       put "$src" "$JAVA_SLICE/${out_rel#main/}" ;;
      functional/*) [ "$MODE" = functional ] || continue; put "$src" "$JAVA_SLICE/${out_rel#functional/}" ;;
      test/adapter/in/controller/*) [ "$MODE" = functional ] && continue; put "$src" "$SVC/src/test/java/$ROOT_PATH/$FEATURE/${out_rel#test/}" ;;
      test/*)       put "$src" "$SVC/src/test/java/$ROOT_PATH/$FEATURE/${out_rel#test/}" ;;
      integrationTest/*) put "$src" "$SVC/src/integrationTest/java/$ROOT_PATH/integration/$FEATURE/${out_rel#integrationTest/}" ;;
      resources/db/changelog/master-include.yaml) : ;;   # appended below, after the fixtures' tables
      resources/*)  put "$src" "$SVC/src/main/${out_rel}" ;;
      *) fail "template with no destination: $rel" ;;
    esac
  done

  # Fixtures: the owner slice and the remote client the templates expect to exist.
  (cd "$SAMPLE_SRC/fixtures" && find . -type f | sed 's|^\./||') | while IFS= read -r rel; do
    case $rel in
      functional-only/*) [ "$MODE" = functional ] || continue; put "$SAMPLE_SRC/fixtures/$rel" "$OUT/${rel#functional-only/}" ;;
      master-include.yaml) : ;;
      *) put "$SAMPLE_SRC/fixtures/$rel" "$OUT/$rel" ;;
    esac
  done

  # Changelog: the owner's table first (the slice's FK points at it), then the slice's.
  grep -v '^#' "$SAMPLE_SRC/fixtures/master-include.yaml" >> "$MASTER"
  grep -v '^#' "$SKILL/templates/resources/db/changelog/master-include.yaml" >> "$MASTER"

  # The error codes templates/README.md says to add to ErrorCode.
  EC=$SVC/src/main/java/$ROOT_PATH/core/validation/ErrorCode.java
  ANCHOR='// Domain codes go here, one block per slice'
  grep -qF "$ANCHOR" "$EC" || fail "ErrorCode.java has no anchor line '$ANCHOR'"
  CODES="$SAMPLE_SRC/error-codes.txt" ANCHOR="$ANCHOR" perl -0pi -e \
    'BEGIN { local $/; open(my $f, "<", $ENV{CODES}) or die "no $ENV{CODES}"; $c = <$f>; } s/(\Q$ENV{ANCHOR}\E\n)/$1$c/' "$EC" \
    || fail "could not insert error codes"
fi

if [ "$MODE" = violation ]; then
  V=$SAMPLE_SRC/violations/$RULE
  [ -f "$V/EXPECT" ] || fail "no violation fixture tests/sample/violations/$RULE/EXPECT"
  [ -d "$V/files" ] && cp -R "$V/files/." "$OUT/"
  [ -f "$V/apply.sh" ] && { (cd "$OUT" && bash "$V/apply.sh") >>"$LOG" 2>&1 || fail "violation $RULE: apply.sh failed"; }
fi

# --- placeholders in contents --------------------------------------------------------
VALUES="$SAMPLE_SRC/values.env" find "$OUT" -type f \( -name '*.java' -o -name '*.gradle' -o -name '*.toml' \
  -o -name '*.xml' -o -name '*.properties' -o -name '*.yaml' -o -name '*.yml' -o -name '*.sql' -o -name 'Dockerfile' \
  -o -name '*.http' -o -name '*.md' -o -name '*.sh' \) -print0 | VALUES="$SAMPLE_SRC/values.env" xargs -0 perl -pi -e '
    BEGIN { open(my $f, "<", $ENV{VALUES}) or die; while (<$f>) { chomp; next if /^\s*(#|$)/; my ($k, $v) = split /=/, $_, 2; $m{$k} = $v; } }
    s/\{\{([A-Za-z_-]+)\}\}/exists $m{$1} ? $m{$1} : "{{$1}}"/ge'

PH='\{\{[A-Za-z][A-Za-z_-]*\}\}'
LEFT=$(grep -rlE "$PH" "$OUT" 2>/dev/null)
if [ -n "$LEFT" ]; then
  first=$(grep -rnE "$PH" "$OUT" | head -1)
  fail "unrendered placeholder in $first"
fi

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
case $MODE in
  violation)
    # A rule that fires only when the app starts (P20's RouteRoleCheck) needs the integration
    # tests: violations/R/TASKS then names the Gradle arguments instead of the default.
    TASKS="check -x integrationTest"
    [ -f "$SAMPLE_SRC/violations/$RULE/TASKS" ] && TASKS=$(tr '\n' ' ' < "$SAMPLE_SRC/violations/$RULE/TASKS")
    # shellcheck disable=SC2086 # TASKS is a list of Gradle arguments
    if ./gradlew $TASKS --continue --console=plain >>"$LOG" 2>&1; then
      fail "violation $RULE: build passed (the rule did not fire)"
    fi
    # EXPECT: line 1 the rule, the other lines what its failure must name (the violating class).
    # For a rule that is a test (ArchUnit), those lines must appear inside THAT test's <failure>:
    # every @ArchTest field is a <testcase> in the report, passing ones included, so finding the
    # rule's name anywhere proves nothing. Other rules (Checkstyle, the compiler) must print every
    # line in the build output.
    python3 - "$SAMPLE_SRC/violations/$RULE/EXPECT" "$LOG" services/*/build/test-results <<'PYEOF' || fail "violation $RULE: the build failed, but not on this rule with this class (read the log)"
import glob, os, re, sys
expect = [l.strip() for l in open(sys.argv[1]) if l.strip()]
rule, names = expect[0], expect[1:]
log = open(sys.argv[2], errors="replace").read()
reports = [f for d in sys.argv[3:] for f in glob.glob(os.path.join(d, "**", "*.xml"), recursive=True)]
cases = []
for f in reports:
    text = open(f, errors="replace").read()
    for m in re.finditer(r'<testcase name="([^"]*)"[^>]*?(?:/>|>(.*?)</testcase>)', text, re.S):
        if m.group(1) == rule:
            cases.append(m.group(2) or "")
if cases:
    failures = [c for c in cases if "<failure" in c]
    ok = any(all(n.replace("<", "&lt;").replace(">", "&gt;") in c or n in c for n in names) for c in failures)
    print(("rule test failed naming " + ", ".join(names)) if ok else "rule test did not fail on " + ", ".join(names))
    sys.exit(0 if ok else 1)
ok = rule in log and all(n in log for n in names)
print("build output names the rule and the class" if ok else "build output does not name " + ", ".join([rule] + names))
sys.exit(0 if ok else 1)
PYEOF
    echo "ok   sample --violation $RULE (failed with: $(tr '\n' ' ' < "$SAMPLE_SRC/violations/$RULE/EXPECT"))"
    ;;
  up)
    [ -f "$SAMPLE_SRC/up.sh" ] || fail "--up not implemented"
    bash "$SAMPLE_SRC/up.sh" "$OUT" >>"$LOG" 2>&1 || fail "smoke test failed"
    echo "ok   sample --up"
    ;;
  *)
    ./gradlew build --console=plain >>"$LOG" 2>&1 || {
      grep -nE 'FAILED|error:|What went wrong' "$LOG" | head -15
      fail "build failed ($MODE)"
    }
    # A green build whose Checkstyle checked nothing is green for the wrong reason (it happened:
    # an exclusion matched the build/ directory the sample lives in).
    checked=$(grep -ho '<file name=' services/*/build/reports/checkstyle/main.xml 2>/dev/null | wc -l | tr -d ' ')
    [ "${checked:-0}" -gt 0 ] || fail "Checkstyle checked no source file ($MODE)"
    grep -E 'tests completed|BUILD SUCCESSFUL' "$LOG" | tail -3
    echo "ok   sample $MODE (Checkstyle checked $checked files)"
    ;;
esac
