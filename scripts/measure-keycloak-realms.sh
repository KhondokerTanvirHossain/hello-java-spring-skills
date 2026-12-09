#!/usr/bin/env bash
# Measures one Keycloak at growing tenant-realm counts (T§6a, R15): start-up, memory and the time
# to provision one more tenant. The result is the realm ceiling the guide states.
#
# Usage: bash scripts/measure-keycloak-realms.sh [--counts 100,300] [--probes 5] [--keep]
#   --counts  realm counts to measure, ascending; a count reuses the realms the one before made
#   --probes  provisioning runs per count: real overlay runs (--create-realm) for fresh tenants
#   --keep    leave the stack up afterwards (docker compose -p elioo-keycloak-scale ... down -v removes it)
# Per count: "ok   keycloak realms=<N> startup=<s>s memory=<MiB>MiB provision=<s>s", then "ceiling <n>".
# Logs: build/keycloak-logs/scale-*.log. Results: build/keycloak-logs/realm-scale.md.
# The stack is its own compose project (elioo-keycloak-scale) on its own ports (SCALE_PORT 18180,
# SCALE_MGMT_PORT 19000), apart from the overlay harness's. It is torn down on exit, failure or
# interrupt unless --keep.
#
# R15: a count passes with start-up <= 120 s, container memory <= 2 GiB and provisioning <= 120 s;
# the ceiling is the largest count that passes.
#
# Bash 3.2 compatible; needs docker (Compose v2), curl, jq, perl and java (for kcadm).

set -u -o pipefail
cd "$(dirname "$0")/.." || exit 2
REPO=$PWD
KC_DIR=skills/elioo-java-style/platform/keycloak
OVERRIDE=tests/keycloak/scale.compose.yml
TEMPLATE=tests/keycloak/realm-template.jq
PROJECT=elioo-keycloak-scale
PORT=${SCALE_PORT:-18180}
MGMT=${SCALE_MGMT_PORT:-19000}
NET=${PROJECT}_default
LOGS=$REPO/build/keycloak-logs
RESULT=$LOGS/realm-scale.md
BATCH=8
MAX_STARTUP=120
MAX_MEMORY_MIB=2048
MAX_PROVISION=120

COUNTS=100,300
PROBES=5
KEEP=0
usage() { echo "usage: $0 [--counts 100,300] [--probes 5] [--keep]" >&2; exit 2; }
while [ $# -gt 0 ]; do
  case $1 in
    --counts) [ $# -ge 2 ] || usage; COUNTS=$2; shift 2 ;;
    --probes) [ $# -ge 2 ] || usage; PROBES=$2; shift 2 ;;
    --keep) KEEP=1; shift ;;
    *) usage ;;
  esac
done
case $PROBES in ''|*[!0-9]*|0) usage ;; esac
PREV=0
for n in $(echo "$COUNTS" | tr ',' ' '); do
  case $n in ''|*[!0-9]*) usage ;; esac
  [ "$n" -ge 2 ] && [ "$n" -gt "$PREV" ] || { echo "--counts must be ascending, each at least 2" >&2; exit 2; }
  PREV=$n
done

fail() { echo "FAIL keycloak-scale: $1"; echo "      logs: $LOGS"; exit 1; }

for tool in docker curl jq perl java; do
  command -v "$tool" >/dev/null 2>&1 || fail "$tool is not installed"
done
free_gb=$(df -Pk / | awk 'NR==2{print int($4/1048576)}')
[ "${free_gb:-0}" -ge 5 ] || fail "only ${free_gb:-0} GB free on /, need 5 GB"

mkdir -p "$LOGS"
WORK=$(mktemp -d) || fail "cannot create a temporary directory"
chmod 700 "$WORK"

compose() { docker compose -p "$PROJECT" -f "$KC_DIR/compose.yml" -f "$OVERRIDE" "$@"; }

cleanup() {
  trap '' INT TERM
  rm -rf "$WORK"
  [ "$KEEP" = 1 ] && return 0
  KEYCLOAK_PORT=$PORT compose down -v >> "$LOGS/scale-down.log" 2>&1
  return 0
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

export KEYCLOAK_PORT=$PORT SCALE_MGMT_PORT=$MGMT

now() { perl -MTime::HiRes=time -e 'printf "%.3f\n", time'; }
elapsed() { awk -v a="$1" -v b="$2" 'BEGIN { printf "%.1f", b - a }'; }
# median of the numbers on stdin, one per line
median() { sort -n | awk '{ v[NR] = $1 } END { if (NR == 0) print "0.0"; else if (NR % 2) printf "%.1f\n", v[(NR + 1) / 2]; else printf "%.1f\n", (v[NR / 2] + v[NR / 2 + 1]) / 2 }'; }
maximum() { sort -n | tail -1 | awk '{ printf "%.1f\n", $1 }'; }

# --- admin API -------------------------------------------------------------------------------
TOKEN=""
sign_in() {
  local body
  body=$(printf 'url = "http://127.0.0.1:%s/realms/master/protocol/openid-connect/token"\ndata = "grant_type=password&client_id=admin-cli&username=admin&password=admin"\n' "$PORT" \
    | curl -sS -f -K - 2>>"$LOGS/scale-admin.log") || fail "cannot sign in as the master admin"
  TOKEN=$(printf '%s' "$body" | jq -r .access_token)
  [ -n "$TOKEN" ] && [ "$TOKEN" != null ] || fail "the master admin token is empty"
}
# admin METHOD PATH [FILE]: prints the body; the HTTP code goes to $WORK/code; returns 1 on >= 400.
admin() {
  local method=$1 path=$2 file=${3:-} out
  out=$(mktemp "$WORK/out.XXXXXX")
  {
    printf 'url = "http://127.0.0.1:%s%s"\nrequest = "%s"\n' "$PORT" "$path" "$method"
    printf 'header = "Authorization: Bearer %s"\nheader = "Content-Type: application/json"\n' "$TOKEN"
    if [ -n "$file" ]; then printf 'data-binary = "@%s"\n' "$file"; fi
  } | curl -sS -o "$out" -w '%{http_code}' -K - > "$out.code" 2>>"$LOGS/scale-admin.log"
  cat "$out"
  local code
  code=$(cat "$out.code" 2>/dev/null)
  rm -f "$out" "$out.code"
  case $code in 2??|3??) return 0 ;; *) echo "admin $method $path -> HTTP ${code:-none}" >> "$LOGS/scale-admin.log"; return 1 ;; esac
}

# --- overlay runs, with a local kcadm ----------------------------------------------------------
# The overlay needs kcadm.sh and the whole client folder next to it (its jars and lib/*.jar).
extract_kcadm() {
  local cid
  cid=$(compose ps -q keycloak) || fail "no keycloak container"
  mkdir -p "$WORK/kc/bin"
  docker cp "$cid:/opt/keycloak/bin/kcadm.sh" "$WORK/kc/bin/kcadm.sh" >> "$LOGS/scale-up.log" 2>&1 \
    && docker cp "$cid:/opt/keycloak/bin/client" "$WORK/kc/bin/client" >> "$LOGS/scale-up.log" 2>&1 \
    || fail "cannot copy kcadm out of the keycloak container"
  chmod +x "$WORK/kc/bin/kcadm.sh"
  KCADM=$WORK/kc/bin/kcadm.sh
}

grep -v '^TEST_USER_ATTRIBUTES=' "$KC_DIR/demo.env" > "$WORK/tenant-realm.env"
# overlay_tenant TENANT_ID LOGFILE: apply-overlay.sh --create-realm for the tenant's realm t-<id>.
overlay_tenant() {
  env KC_URL="http://127.0.0.1:$PORT" KCADM="$KCADM" KC_ADMIN_USER=admin KC_ADMIN_PASSWORD=admin \
    TENANCY=tenant-realm TENANT_ID="$1" KC_REALM="t-$1" KC_ADMIN_REALM=master \
    GATEWAY_ORIGINS=http://tenant.localhost:8080 \
    bash "$KC_DIR/apply-overlay.sh" --env "$WORK/tenant-realm.env" --create-realm > "$2" 2>&1
}

# --- realms ---------------------------------------------------------------------------------------
# tenant_realm_count: the t-* realms Keycloak holds now.
tenant_realm_count() {
  sign_in
  admin GET "/admin/realms?briefRepresentation=true" | jq '[.[] | select(.realm | startswith("t-"))] | length'
}

# create_realms HAVE WANT: realms t-s0001.. from the template, BATCH requests at a time.
create_realms() {
  local have=$1 want=$2 i=$1 running=0 fails=$WORK/create.fail
  rm -f "$fails"
  sign_in
  while [ "$i" -lt "$want" ]; do
    (
      id=$(printf 's%04d' "$i")
      jq --arg realm "t-$id" --arg tenant "$id" --arg seed_realm t-seed --arg seed_tenant seed \
        -f "$TEMPLATE" "$WORK/seed-export.json" > "$WORK/realm-$id.json" \
        && admin POST /admin/realms "$WORK/realm-$id.json" >/dev/null || echo "$id" >> "$fails"
      rm -f "$WORK/realm-$id.json"
    ) &
    i=$((i + 1))
    running=$((running + 1))
    if [ "$running" -ge "$BATCH" ]; then
      wait; running=0
      sign_in # a token lives 60 s; a fresh one every batch
    fi
  done
  wait
  [ ! -s "$fails" ] || fail "realms not created: $(tr '\n' ' ' < "$fails") (see $LOGS/scale-admin.log)"
}

# warm_realms: one discovery read per tenant realm, BATCH at a time, so each realm is loaded.
warm_realms() {
  local realm running=0
  sign_in
  for realm in $(admin GET "/admin/realms?briefRepresentation=true" | jq -r '.[] | select(.realm | startswith("t-")) | .realm'); do
    curl -sS -f -o /dev/null "http://127.0.0.1:$PORT/realms/$realm/.well-known/openid-configuration" 2>>"$LOGS/scale-admin.log" &
    running=$((running + 1))
    if [ "$running" -ge "$BATCH" ]; then wait; running=0; fi
  done
  wait
}

# restart_timed: restart keycloak; prints the seconds until /health/ready on the management port is 200.
restart_timed() {
  local t0 t1 code
  t0=$(now)
  compose restart keycloak >> "$LOGS/scale-restart.log" 2>&1 || fail "docker compose restart keycloak failed"
  while :; do
    code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 2 "http://127.0.0.1:$MGMT/health/ready" 2>/dev/null)
    [ "$code" = 200 ] && break
    t1=$(now)
    [ "$(awk -v a="$t0" -v b="$t1" 'BEGIN { print (b - a > 600) }')" = 0 ] \
      || fail "keycloak was not ready 600 s after a restart (see $LOGS/scale-restart.log)"
    sleep 0.5
  done
  t1=$(now)
  elapsed "$t0" "$t1"
}

# container_mib: the keycloak container's memory in MiB, from docker stats.
container_mib() {
  docker stats --no-stream --format '{{.MemUsage}}' "$(compose ps -q keycloak)" | awk '{
    v = $1; n = v + 0
    if (v ~ /GiB$/) n *= 1024; else if (v ~ /KiB$/) n /= 1024; else if (v ~ /kB$/) n /= 1024; else if (v ~ /MiB$/) n = n; else n /= 1048576
    printf "%.0f\n", n }'
}
heap_mib() {
  curl -sS -f --max-time 30 "http://127.0.0.1:$MGMT/metrics" 2>>"$LOGS/scale-admin.log" \
    | awk '/^jvm_memory_used_bytes\{/ && /area="heap"/ { s += $NF } END { printf "%.0f\n", s / 1048576 }'
}

# --- up --------------------------------------------------------------------------------------------
echo "keycloak-scale: starting $PROJECT (production mode, 2 GiB) on port $PORT"
: > "$LOGS/scale-up.log"
compose up -d --wait --wait-timeout 300 postgres keycloak >> "$LOGS/scale-up.log" 2>&1 \
  || fail "the stack did not come up (see $LOGS/scale-up.log)"
extract_kcadm

# --- seed realm and the template -----------------------------------------------------------------------
overlay_tenant seed "$LOGS/scale-seed.log" || fail "the overlay failed for t-seed (see $LOGS/scale-seed.log)"
sign_in
admin POST "/admin/realms/t-seed/partial-export?exportClients=true&exportGroupsAndRoles=true" > "$WORK/seed-export.json" \
  || fail "partial export of t-seed failed (see $LOGS/scale-admin.log)"
jq -e '.clients | length > 0' "$WORK/seed-export.json" >/dev/null || fail "the export of t-seed holds no clients"
KC_VERSION=$(admin GET /admin/serverinfo | jq -r '.systemInfo.version // "unknown"')
CPUS=$(docker info --format '{{.NCPU}}' 2>/dev/null)
DOCKER_GIB=$(docker info --format '{{.MemTotal}}' 2>/dev/null | awk '{ printf "%.1f", $1 / 1073741824 }')
echo "ok   keycloak seed realm t-seed (Keycloak $KC_VERSION)"

# --- the counts ------------------------------------------------------------------------------------------
ROWS=$WORK/rows.md
: > "$ROWS"
CEILING=0
write_result() {
  {
    echo "# Keycloak realm count"
    echo
    echo "- Date: $(date +%Y-%m-%d)"
    echo "- Keycloak: $KC_VERSION, production mode, container limit 2 GiB"
    echo "- Machine: $CPUS CPUs, Docker memory ${DOCKER_GIB} GiB"
    echo "- Provisioning: $PROBES overlay run(s) per count (--create-realm for a fresh tenant); start-up is the median of 3 restarts"
    echo
    echo "| realms | start-up s | memory MiB | heap MiB | provision median s | provision max s |"
    echo "|---|---|---|---|---|---|"
    cat "$ROWS"
    echo
    echo "Ceiling (R15: start-up <= $MAX_STARTUP s, memory <= 2 GiB, provisioning <= $MAX_PROVISION s): $CEILING"
  } > "$RESULT"
}

for N in $(echo "$COUNTS" | tr ',' ' '); do
  have=$(tenant_realm_count) || fail "cannot count the realms"
  t0=$(now)
  [ "$have" -ge "$N" ] || create_realms "$have" "$N"
  t1=$(now)
  echo "keycloak-scale: $N realms ready ($((N - have)) created in $(elapsed "$t0" "$t1") s)"
  [ "$(tenant_realm_count)" = "$N" ] || fail "Keycloak holds $(tenant_realm_count) tenant realms, expected $N"

  # provisioning: real overlay runs for fresh tenants; each probe realm goes again, so the count stays N
  : > "$WORK/prov.txt"
  k=1
  while [ "$k" -le "$PROBES" ]; do
    pid="p${N}x${k}"
    p0=$(now)
    overlay_tenant "$pid" "$LOGS/scale-probe-$N-$k.log" || fail "provisioning probe t-$pid failed (see $LOGS/scale-probe-$N-$k.log)"
    p1=$(now)
    elapsed "$p0" "$p1" >> "$WORK/prov.txt"; echo >> "$WORK/prov.txt"
    sign_in
    admin DELETE "/admin/realms/t-$pid" >/dev/null || fail "cannot delete probe realm t-$pid"
    k=$((k + 1))
  done
  grep -v '^$' "$WORK/prov.txt" > "$WORK/prov.clean"
  prov_med=$(median < "$WORK/prov.clean")
  prov_max=$(maximum < "$WORK/prov.clean")

  # start-up: three restarts, the median
  : > "$WORK/start.txt"
  for r in 1 2 3; do
    restart_timed >> "$WORK/start.txt" || exit 1
    echo >> "$WORK/start.txt"
  done
  grep -v '^$' "$WORK/start.txt" > "$WORK/start.clean"
  startup=$(median < "$WORK/start.clean")

  # memory: after the last restart, every realm read once, then docker stats and the heap
  warm_realms
  mem=$(container_mib)
  heap=$(heap_mib)

  echo "| $N | $startup | $mem | $heap | $prov_med | $prov_max |" >> "$ROWS"
  if awk -v s="$startup" -v m="$mem" -v p="$prov_max" -v ms="$MAX_STARTUP" -v mm="$MAX_MEMORY_MIB" -v mp="$MAX_PROVISION" \
       'BEGIN { exit !(s <= ms && m <= mm && p <= mp) }'; then
    CEILING=$N
  fi
  write_result
  echo "ok   keycloak realms=$N startup=${startup}s memory=${mem}MiB provision=${prov_med}s"
done

write_result
echo "ceiling $CEILING"
echo "results: $RESULT"
