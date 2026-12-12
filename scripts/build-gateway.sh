#!/usr/bin/env bash
# Proof harness for the gateway (P49): skills/elioo-java-style/platform/gateway.
#
# Checks the gateway's kit copies for drift, copies the gateway to build/gateway/ (fresh) and
# builds it, as a platform repository would.
#
# Usage: bash scripts/build-gateway.sh [--tests <pattern>]... | --image [TAG] | --up [--tenancy] [--demo reactive|servlet]
#   (no flag)        ./gradlew build: unit and integration tests, Checkstyle, Spotless, JaCoCo
#   --tests PATTERN  only the tests matching PATTERN, in both suites (repeat the flag for more);
#                    the pattern is given to each suite's task, as Gradle binds --tests per task
#   --image [TAG]    only the image, from the laid-out copy (no tests), tagged TAG (default
#                    elioo-gateway:local, the tag the demos' docker-compose.yml runs); for
#                    scripts/build-demo-images.sh
#   --up             builds (as with no flag), then runs tests/gateway/up.sh: the demo's whole platform
#                    behind the gateway in compose project elioo-gw-smoke-<demo>, with its smoke test;
#                    the stack, its volumes and the images it built are removed at the end
#   --tenancy        with --up only (R25): runs tests/tenancy/up.sh instead, the demo with its tenancy overlay
#                    (docker-compose.tenancy.yml: the tenant registry and four tenants) in compose project
#                    elioo-tn-smoke-<demo>; "ok   gateway --up --tenancy (<demo>)"
#   --demo reactive|servlet  which demo --up runs: demo/ (reactive, the default) or demo-servlet/
# Logs: build/gateway-logs/<mode>.log (--up: up-<demo>.log; --up --tenancy: up-tenancy-<demo>.log).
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
IMAGE_ONLY=0
IMAGE_TAG=elioo-gateway:local
DEMO=reactive
DEMO_SET=0
TENANCY=0
PATTERNS=()
usage() { echo "usage: $0 [--tests <pattern>]... | --image [TAG] | --up [--tenancy] [--demo reactive|servlet]" >&2; exit 2; }
while [ $# -gt 0 ]; do
  case $1 in
    --tests) [ $# -ge 2 ] && [ -n "$2" ] || usage; PATTERNS+=("$2"); shift 2 ;;
    --image)
      IMAGE_ONLY=1; shift
      if [ $# -gt 0 ] && [ "${1#--}" = "$1" ]; then IMAGE_TAG=$1; shift; fi ;;
    --up) UP=1; shift ;;
    --tenancy) TENANCY=1; shift ;;
    --demo) [ $# -ge 2 ] || usage; case $2 in reactive|servlet) DEMO=$2 ;; *) usage ;; esac; DEMO_SET=1; shift 2 ;;
    *) usage ;;
  esac
done
[ "$UP" = 1 ] || [ "$DEMO_SET" = 0 ] || usage
[ "$UP" = 1 ] || [ "$TENANCY" = 0 ] || usage
[ $((UP + IMAGE_ONLY + (${#PATTERNS[@]} > 0 ? 1 : 0))) -le 1 ] || usage
if [ "$UP" = 1 ]; then
  MODE=up
elif [ "$IMAGE_ONLY" = 1 ]; then
  MODE=image
elif [ ${#PATTERNS[@]} -gt 0 ]; then
  MODE=tests
fi
DEMO_DIR=demo
[ "$DEMO" = servlet ] && DEMO_DIR=demo-servlet

mkdir -p "$LOGS"
LOG=$LOGS/$MODE.log
[ "$MODE" = up ] && LOG=$LOGS/up-$DEMO_DIR.log
[ "$MODE" = up ] && [ "$TENANCY" = 1 ] && LOG=$LOGS/up-tenancy-$DEMO_DIR.log
: > "$LOG"
fail() { echo "FAIL gateway: $1"; echo "      log: $LOG"; exit 1; }

[ -d "$SRC" ] || fail "no $SRC"

# --- drift: the gateway's kit copies equal the kit's (one engine: check-skill.sh) --------
if ! bash scripts/check-skill.sh platform_gateway >>"$LOG" 2>&1; then
  first=$(grep -m1 '^FAIL platform: ' "$LOG")
  fail "${first#FAIL platform: }"
fi

# --- manifests: plain YAML, parsed (kubectl when there is one, else a YAML library) ------------------
shopt -s nullglob
manifests=("$SRC"/k8s/*.yaml)
shopt -u nullglob
[ ${#manifests[@]} -gt 0 ] || fail "no k8s manifests"
# The offline manifest check. kubectl never reads the caller's kubeconfig here: it gets a throwaway one whose only
# cluster is http://127.0.0.1:1 (nothing listens) with no credentials, so it asks no real cluster anything and
# cannot prompt (stdin is /dev/null). With no API server, `kubectl apply --dry-run=client --validate=false`
#   CAN catch: invalid YAML/JSON, a document with no "kind", an empty file
#   CANNOT catch: a missing apiVersion or metadata.name, a wrong field type, an unknown kind (each needs API
#                 discovery, i.e. a server; kubectl then only reports it cannot reach one)
# The YAML parse after it (run for every manifest) therefore also requires apiVersion, kind and metadata.name in each document.
# The build fails only when kubectl's output names a problem in the file itself, one of (kubectl 1.3x):
#   "unable to decode"                       e.g. unable to decode "x.yaml": Object 'Kind' is missing in '{...}'
#   "Object 'Kind' is missing"
#   "error parsing"                          e.g. error parsing x.yaml: error converting YAML to JSON: yaml: line 1: ...
#   "error converting YAML to JSON"
#   "json: cannot unmarshal"
#   "couldn't get version/kind"
#   "no objects passed to apply"             an empty file
# Any other output (connection refused, unable to recognize ... Get "http://127.0.0.1:1/api", a credentials prompt,
# a warning) is "no server to ask" and falls back to the YAML parse below, which every document must pass.
KUBECTL_MANIFEST_ERROR="unable to decode|Object 'Kind' is missing|error parsing|error converting YAML to JSON|json: cannot unmarshal|couldn't get version/kind|no objects passed to apply"
KUBECONFIG_ISOLATED=$(mktemp)
trap 'rm -f "$KUBECONFIG_ISOLATED"' EXIT
cat >"$KUBECONFIG_ISOLATED" <<'KUBECONFIG_EOF'
apiVersion: v1
kind: Config
clusters:
- name: none
  cluster: {server: "http://127.0.0.1:1"}
contexts:
- name: none
  context: {cluster: none, user: none}
current-context: none
users:
- name: none
  user: {}
KUBECONFIG_EOF
for f in "${manifests[@]}"; do
  if command -v kubectl >/dev/null 2>&1; then
    kubectl_out=$(KUBECONFIG="$KUBECONFIG_ISOLATED" kubectl apply --dry-run=client --validate=false -f "$f" 2>&1 </dev/null) \
      && kubectl_rc=0 || kubectl_rc=$?
    echo "$kubectl_out" >>"$LOG"
    if [ "$kubectl_rc" -ne 0 ] && echo "$kubectl_out" | grep -qE "$KUBECTL_MANIFEST_ERROR"; then
      fail "kubectl rejects ${f#$REPO/}: $(echo "$kubectl_out" | grep -m1 -iE '^error' || echo "$kubectl_out" | tail -1)"
    fi
  fi
  # kubectl found no manifest error (or is missing): every document must still parse, and carry the three fields
  # kubectl cannot check offline: apiVersion, kind and metadata.name. An empty document (a stray "---") is skipped.
  if python3 -c 'import yaml' 2>/dev/null; then
    python3 -c '
import sys, yaml
bad = []
for i, d in enumerate(yaml.safe_load_all(open(sys.argv[1])), 1):
    if d is None:
        continue
    if not isinstance(d, dict):
        bad.append("document %d is not a mapping" % i)
        continue
    meta = d.get("metadata")
    for field, ok in (("apiVersion", d.get("apiVersion")), ("kind", d.get("kind")),
                      ("metadata.name", meta.get("name") if isinstance(meta, dict) else None)):
        if not ok:
            bad.append("document %d has no %s" % (i, field))
if bad:
    sys.exit("; ".join(bad))
' "$f" >>"$LOG" 2>&1 || fail "${f#$REPO/} does not parse or lacks apiVersion, kind or metadata.name: $(tail -1 "$LOG")"
  elif command -v ruby >/dev/null 2>&1; then
    ruby -ryaml -e '
bad = []
YAML.load_stream(File.read(ARGV[0])).each_with_index do |d, i|
  next if d.nil?
  unless d.is_a?(Hash)
    bad << "document #{i + 1} is not a mapping"
    next
  end
  meta = d["metadata"]
  [["apiVersion", d["apiVersion"]], ["kind", d["kind"]], ["metadata.name", meta.is_a?(Hash) ? meta["name"] : nil]].each do |field, v|
    bad << "document #{i + 1} has no #{field}" if v.nil? || v.to_s.empty?
  end
end
abort(bad.join("; ")) unless bad.empty?
' "$f" >>"$LOG" 2>&1 || fail "${f#$REPO/} does not parse or lacks apiVersion, kind or metadata.name: $(tail -1 "$LOG")"
  else
    fail "no kubectl, PyYAML or ruby to check ${f#$REPO/}"
  fi
done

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

# --- --image: the image alone, from the laid-out copy ------------------------------------------------
if [ "$MODE" = image ]; then
  free=$(df -Pk "$REPO" | awk 'NR == 2 { print int($4 / 1048576) }')
  [ "${free:-0}" -ge 5 ] || fail "under 5 GB free: not building the image"
  docker build -t "$IMAGE_TAG" "$OUT" >>"$LOG" 2>&1 || fail "image build failed"
  echo "ok   gateway image $IMAGE_TAG"
  exit 0
fi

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
# --- image: builds from the laid-out project and runs as uid 10001 ------------------------------------
if [ "$MODE" = build ]; then
  free=$(df -Pk "$REPO" | awk 'NR == 2 { print int($4 / 1048576) }')
  [ "${free:-0}" -ge 5 ] || fail "under 5 GB free: not building the image"
  IMAGE=elioo-gw-image-check:$$
  docker build -t "$IMAGE" "$OUT" >>"$LOG" 2>&1 || fail "image build failed"
  uid=$(docker run --rm --entrypoint id "$IMAGE" -u 2>>"$LOG")
  docker rmi "$IMAGE" >>"$LOG" 2>&1
  [ "$uid" = 10001 ] || fail "the image runs as uid '$uid', not 10001"
  echo "ok   gateway image (uid=$uid), ${#manifests[@]} manifests"
fi
if [ "$MODE" = tests ]; then
  echo "ok   gateway --tests ${PATTERNS[*]} ($total tests)"
else
  echo "ok   gateway build ($total tests)"
fi

# --- --up: the demo's whole platform behind the gateway, and the smoke ----------------------------
if [ "$MODE" = up ]; then
  cd "$REPO" || exit 2
  SMOKE=tests/gateway/up.sh UP_NAME="--up"
  [ "$TENANCY" = 1 ] && SMOKE=tests/tenancy/up.sh UP_NAME="--up --tenancy"
  bash "$SMOKE" "$REPO/$DEMO_DIR" >>"$LOG" 2>&1 || {
    grep -E '^(== |FAIL)' "$LOG" | tail -5
    fail "smoke test failed ($DEMO_DIR)"
  }
  echo "ok   gateway $UP_NAME ($DEMO_DIR)"
fi
