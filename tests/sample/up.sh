#!/usr/bin/env bash
# Smoke test for the rendered sample (build-sample.sh --up): the image, the compose stack, a real
# token from the mock issuer, a create, its retry with the same Idempotency-Key (P44), a read
# through the API, a continued traceparent whose trace and metrics reach the development backend
# through the local Collector, JSON logs on stdout (P42, P43).
# Usage: bash tests/sample/up.sh <rendered sample dir>
# The compose project, the image tag and the host ports can be set from the environment, so two
# checkouts can run the smoke test side by side on one Docker daemon:
#   SMOKE_PROJECT, SMOKE_IMAGE, POSTGRES_PORT, AUTH_PORT, APP_PORT,
#   OTLP_GRPC_PORT, OTLP_HTTP_PORT, GRAFANA_PORT, TEMPO_PORT, PROMETHEUS_PORT (defaults below).
set -euo pipefail
# shellcheck source=tests/lib/health.sh
. "$(dirname "$0")/../lib/health.sh"
cd "$1"

export IMAGE=${SMOKE_IMAGE:-elioo-sample-meds:smoke}
export POSTGRES_PORT=${POSTGRES_PORT:-55433} AUTH_PORT=${AUTH_PORT:-58090} APP_PORT=${APP_PORT:-58080}
export OTLP_GRPC_PORT=${OTLP_GRPC_PORT:-54317} OTLP_HTTP_PORT=${OTLP_HTTP_PORT:-54318} \
  GRAFANA_PORT=${GRAFANA_PORT:-53000} TEMPO_PORT=${TEMPO_PORT:-53200} PROMETHEUS_PORT=${PROMETHEUS_PORT:-59090}
PROJECT=${SMOKE_PROJECT:-elioo-sample-smoke}
compose() { docker compose -p "$PROJECT" --profile app --profile telemetry "$@"; }
cleanup() { compose down -v --remove-orphans >/dev/null 2>&1 || true; }
trap cleanup EXIT
step() { echo "== $*"; }
# A telemetry failure shows what the Collector and the backend said.
telemetry_fail() { echo "FAIL: $*"; compose logs --tail 80 otel-collector lgtm || true; exit 1; }

step "image"
docker build -q -t "$IMAGE" . >/dev/null
uid=$(docker run --rm --entrypoint id "$IMAGE" -u)
[ "$uid" = "10001" ] || { echo "FAIL: the image runs as uid $uid, not 10001"; exit 1; }
echo "uid=$uid"

step "stack"
cleanup
compose up -d --no-build
for i in $(seq 1 90); do
  health=$(curl -s "localhost:$APP_PORT/actuator/health" || true)
  health_up <<<"$health" && break
  sleep 2
done
if health_up <<<"${health:-}"; then echo "health=UP"; else echo "FAIL: health never UP: ${health:-none}"; compose logs --tail 80 meds; exit 1; fi

step "token from the mock issuer (issuer as the service sees it: http://mock-auth:8080/default)"
token=$(curl -s -H "Host: mock-auth:8080" -X POST "localhost:$AUTH_PORT/default/token" \
  -d grant_type=client_credentials -d client_id=smoke-user -d client_secret=any -d role=PATIENT \
  | python3 -c 'import json,sys; print(json.load(sys.stdin)["access_token"])')
[ -n "$token" ] || { echo "FAIL: no token"; exit 1; }

step "no token is 401"
code=$(curl -s -o /dev/null -w '%{http_code}' "localhost:$APP_PORT/api/v1/meds/patient/readings?type=EXAMPLE")
[ "$code" = "401" ] || { echo "FAIL: no-token request answered $code"; exit 1; }

step "seed the caller's patient row"
compose exec -T postgres psql -q -U elioo -d meds -c \
  "INSERT INTO meds.patient (id, identity) VALUES (gen_random_uuid(), 'smoke-user')"

step "create"
key=$(uuidgen)
create() {
  curl -s -w '\n%{http_code}' -X POST "localhost:$APP_PORT/api/v1/meds/patient/readings" \
    -H "Authorization: Bearer $token" -H 'Content-Type: application/json' -H "Idempotency-Key: $key" \
    -d '{ "type": "EXAMPLE", "value": 120 }'
}
created=$(create)
[ "$(echo "$created" | tail -1)" = "201" ] || { echo "FAIL: create answered: $created"; compose logs --tail 80 meds; exit 1; }
id=$(echo "$created" | head -1 | python3 -c 'import json,sys; print(json.load(sys.stdin)["data"]["id"])')
echo "created id=$id"

step "retry with the same key"
retried=$(create)
[ "$(echo "$retried" | tail -1)" = "201" ] || { echo "FAIL: retry answered: $retried"; compose logs --tail 80 meds; exit 1; }
retry_id=$(echo "$retried" | head -1 | python3 -c 'import json,sys; print(json.load(sys.stdin)["data"]["id"])')
[ "$retry_id" = "$id" ] || { echo "FAIL: the retry answered id $retry_id, not $id"; exit 1; }
echo "replayed id=$retry_id"

step "list contains it"
listed=$(curl -s "localhost:$APP_PORT/api/v1/meds/patient/readings?type=EXAMPLE" -H "Authorization: Bearer $token")
echo "$listed" | grep -q "$id" || { echo "FAIL: list does not contain $id: $listed"; exit 1; }

step "traceparent continues"
# The caller's W3C trace (the gateway's, in production) is continued: its trace id is Trace-Id (P42).
T=$(python3 -c 'import secrets; print(secrets.token_hex(16))')
traced=$(curl -s -o /dev/null -D - "localhost:$APP_PORT/api/v1/meds/patient/readings?type=EXAMPLE" \
  -H "Authorization: Bearer $token" -H "traceparent: 00-$T-00f067aa0ba902b7-01" \
  | tr -d '\r' | awk -F': ' 'tolower($1) == "trace-id" { print $2 }')
[ "$traced" = "$T" ] || telemetry_fail "Trace-Id is '$traced', not the traceparent's trace id $T"
echo "Trace-Id=$T"

step "the trace reached the backend"
# app -> OTLP/HTTP -> otel-collector -> OTLP/gRPC -> lgtm (Tempo).
for i in $(seq 1 30); do
  code=$(curl -s -o /dev/null -w '%{http_code}' "localhost:$TEMPO_PORT/api/traces/$T" || true)
  [ "$code" = "200" ] && break
  sleep 2
done
[ "$code" = "200" ] || telemetry_fail "Tempo never found trace $T (last answer: $code)"
echo "trace $T in Tempo"

step "metrics reached the backend"
# The OTLP meter registry pushes every MANAGEMENT_OTLP_METRICS_EXPORT_STEP (10s in compose).
for i in $(seq 1 30); do
  series=$(curl -s "localhost:$PROMETHEUS_PORT/api/v1/query" \
    --data-urlencode 'query=count({__name__=~"http_server_requests.*",job="meds"})' \
    | python3 -c 'import json,sys; print(len(json.load(sys.stdin)["data"]["result"]))' 2>/dev/null || echo 0)
  [ "$series" != "0" ] && break
  sleep 2
done
[ "$series" != "0" ] || telemetry_fail "Prometheus has no http_server_requests series for job meds"
echo "http_server_requests series in Prometheus"

step "JSON logs on stdout"
# The image runs without the local profile, as production does: every line on the container's
# stdout is one JSON object (GUIDE §7, P43), so a banner or a Logback status line fails the smoke.
# Only stdout is read: the JVM's own warnings go to stderr and are not the service's log.
docker logs "$(compose ps -q meds)" 2>/dev/null | python3 -c '
import json, sys
trace_id = sys.argv[1]
lines = []
fail = []
for number, raw in enumerate(sys.stdin, 1):
    raw = raw.strip()
    if not raw:
        continue
    try:
        line = json.loads(raw)
    except ValueError:
        line = None
    if not isinstance(line, dict):
        fail.append("stdout line %d is not a JSON object: %s" % (number, raw[:120]))
        continue
    lines.append(line)
if not any(str(line.get("message", "")).startswith("Request received") for line in lines):
    fail.append("no JSON line whose message starts with Request received")
if not any(line.get("userId") == "smoke-user" for line in lines):
    fail.append("no JSON line carries the caller userId smoke-user")
if not any(line.get("Trace-Id") == trace_id for line in lines):
    fail.append("no JSON line carries the continued Trace-Id " + trace_id)
expected = {"service.name": "meds", "service.version": "local", "deployment.environment": "local"}
for line in lines:
    wrong = {k: line.get(k) for k, v in expected.items() if line.get(k) != v}
    if wrong:
        fail.append("a JSON line has %s: %s" % (wrong, str(line.get("message", ""))[:80]))
        break
for f in fail[:10]:
    print("FAIL: " + f)
if len(fail) > 10:
    print("FAIL: ... and %d more" % (len(fail) - 10))
if fail:
    sys.exit(1)
print("json lines=%d, every stdout line JSON" % len(lines))
' "$T" || { compose logs --tail 40 meds; exit 1; }

echo "SMOKE OK"
