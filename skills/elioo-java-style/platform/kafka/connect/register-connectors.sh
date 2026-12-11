#!/usr/bin/env bash
# Registers every rendered connector (*.json from render-connector.sh) of a directory with Connect and
# waits until each connector and task is RUNNING. PUT /connectors/<name>/config is idempotent: a re-run
# changes nothing when the config is the same.
# Usage: register-connectors.sh <dir>        (CONNECT_URL, default http://localhost:8083)
# Exit 0 when all run; a FAILED connector or task, or an HTTP error from Connect (its body is printed), exits 1 at once;
# any other state that does not become RUNNING in time prints its trace on stderr and exits 1; usage errors exit 2.
set -u -o pipefail
[ $# -eq 1 ] && [ -d "$1" ] || { echo "usage: $0 <dir with connector *.json>" >&2; exit 2; }
DIR=$1
URL=${CONNECT_URL:-http://localhost:8083}
TIMEOUT=${CONNECT_WAIT_SECONDS:-180}
command -v curl > /dev/null 2>&1 && command -v jq > /dev/null 2>&1 || { echo "needs curl and jq" >&2; exit 2; }

deadline=$((SECONDS + TIMEOUT))
until curl -sf "$URL/connectors" > /dev/null; do
  [ $SECONDS -lt $deadline ] || { echo "Connect did not answer GET $URL/connectors in ${TIMEOUT}s" >&2; exit 1; }
  sleep 2
done

names=()
for f in "$DIR"/*.json; do
  [ -f "$f" ] || continue
  name=$(jq -er '.name' "$f") || { echo "$f has no name" >&2; exit 1; }
  body=$(mktemp) || exit 1
  code=$(jq -e '.config' "$f" | curl -s -o "$body" -w '%{http_code}' -X PUT -H 'Content-Type: application/json' --data @- \
    "$URL/connectors/$name/config")
  case $code in
    200|201) rm -f "$body" ;;
    *) echo "PUT $name failed with HTTP $code: $(cat "$body")" >&2; rm -f "$body"; exit 1 ;;
  esac
  names+=("$name")
done
[ ${#names[@]} -gt 0 ] || { echo "no *.json in $DIR" >&2; exit 1; }

deadline=$((SECONDS + TIMEOUT))
while :; do
  bad=""
  for name in "${names[@]}"; do
    status=$(curl -sf "$URL/connectors/$name/status") || { bad="$name: no status yet"; continue; }
    # Every connector and every task must be RUNNING; the connector needs at least one task.
    if ! echo "$status" | jq -e '.connector.state == "RUNNING" and (.tasks | length > 0) and all(.tasks[]; .state == "RUNNING")' > /dev/null; then
      bad="$name: $(echo "$status" | jq -r '[.connector.state] + [.tasks[].state] | join(",")')"
      trace=$(echo "$status" | jq -r '[.connector.trace // empty, (.tasks[].trace // empty)] | first // empty')
      [ -z "$trace" ] || { echo "trace: $trace" >&2; }
      # A FAILED connector or task does not recover by waiting: stop now with its trace.
      if echo "$status" | jq -e '.connector.state == "FAILED" or any(.tasks[]; .state == "FAILED")' > /dev/null; then
        echo "$name FAILED: $bad" >&2
        exit 1
      fi
    fi
  done
  [ -z "$bad" ] && { echo "ok   ${#names[@]} connectors running"; exit 0; }
  [ $SECONDS -lt $deadline ] || { echo "not RUNNING after ${TIMEOUT}s: $bad" >&2; exit 1; }
  sleep 3
done
