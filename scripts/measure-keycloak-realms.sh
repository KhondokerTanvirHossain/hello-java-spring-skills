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
# R15: a count passes with start-up <= 120 s, container memory below the limit and provisioning <= 120 s;
# the ceiling is the largest count that passes (0 if none). Memory: the container is held to 2 GiB
# (mem_limit), so docker stats can never read above it. The memory criterion therefore fails when
# Keycloak was OOM-killed or restarted on its own during the count (docker inspect State.OOMKilled /
# RestartCount against the count's start) or when the reading is >= 95% of the limit (1946 MiB).
# A count that fails (a realm not created, a probe failing, Keycloak not ready, a realm not loaded,
# the memory rule) is recorded as a failing row with its reason in the result column; the next count
# is measured only if Keycloak is still usable. "ceiling <n>" is always printed and written. The exit
# status is non-zero only for infrastructure failures (tools, disk, the stack, the seed realm).
# A leftover elioo-keycloak-scale stack is removed (down -v) at the start, so a rerun never reuses one.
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
MEM_LIMIT_MIB=2048
MEM_FAIL_MIB=1946 # 95% of the limit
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

REASON=""
fail() { echo "FAIL keycloak-scale: $1"; echo "      logs: $LOGS"; exit 1; }

for tool in docker curl jq perl java; do
  command -v "$tool" >/dev/null 2>&1 || fail "$tool is not installed"
done
free_gb=$(df -Pk / | awk 'NR==2{print int($4/1048576)}')
[ "${free_gb:-0}" -ge 5 ] || fail "only ${free_gb:-0} GB free on /, need 5 GB"

mkdir -p "$LOGS"
rm -f "$RESULT" # a result from an earlier run must never stand for this one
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

# a leftover stack of this project (an earlier --keep or an aborted run) is removed, never reused
: > "$LOGS/scale-down.log"
compose down -v >> "$LOGS/scale-down.log" 2>&1 || fail "cannot remove a leftover $PROJECT stack (see $LOGS/scale-down.log)"

now() { perl -MTime::HiRes=time -e 'printf "%.3f\n", time'; }
elapsed() { awk -v a="$1" -v b="$2" 'BEGIN { printf "%.1f", b - a }'; }
# median of the numbers on stdin, one per line
median() { sort -n | awk '{ v[NR] = $1 } END { if (NR == 0) print "0.0"; else if (NR % 2) printf "%.1f\n", v[(NR + 1) / 2]; else printf "%.1f\n", (v[NR / 2] + v[NR / 2 + 1]) / 2 }'; }
maximum() { sort -n | tail -1 | awk '{ printf "%.1f\n", $1 }'; }

# --- admin API -------------------------------------------------------------------------------
TOKEN=""
# sign_in_try: 0 and TOKEN set, or 1 (count-level code uses this); sign_in is the infrastructure form.
sign_in_try() {
  local body
  body=$(printf 'url = "http://127.0.0.1:%s/realms/master/protocol/openid-connect/token"\ndata = "grant_type=password&client_id=admin-cli&username=admin&password=admin"\n' "$PORT" \
    | curl -sS -f --max-time 60 -K - 2>>"$LOGS/scale-admin.log") || return 1
  TOKEN=$(printf '%s' "$body" | jq -r .access_token 2>/dev/null)
  [ -n "$TOKEN" ] && [ "$TOKEN" != null ]
}
sign_in() { sign_in_try || fail "cannot sign in as the master admin"; }
# admin METHOD PATH [FILE]: prints the body; the HTTP code goes to $WORK/code; returns 1 on >= 400.
admin() {
  local method=$1 path=$2 file=${3:-} out
  out=$(mktemp "$WORK/out.XXXXXX")
  {
    printf 'url = "http://127.0.0.1:%s%s"\nrequest = "%s"\n' "$PORT" "$path" "$method"
    printf 'header = "Authorization: Bearer %s"\nheader = "Content-Type: application/json"\n' "$TOKEN"
    if [ -n "$file" ]; then printf 'data-binary = "@%s"\n' "$file"; fi
  } | curl -sS --max-time 120 -o "$out" -w '%{http_code}' -K - > "$out.code" 2>>"$LOGS/scale-admin.log"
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
# tenant_realm_count: the t-* realms Keycloak holds now; 1 if it cannot be read.
tenant_realm_count() {
  sign_in_try || return 1
  admin GET "/admin/realms?briefRepresentation=true" | jq '[.[] | select(.realm | startswith("t-"))] | length'
}

# create_realms HAVE WANT: realms t-s0001.. from the template, BATCH requests at a time.
# Returns 1 with REASON set when a realm was not created.
create_realms() {
  local have=$1 want=$2 i=$1 running=0 fails=$WORK/create.fail
  rm -f "$fails"
  sign_in_try || { REASON="admin sign-in failed while creating realms"; return 1; }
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
      sign_in_try || { REASON="admin sign-in failed while creating realms"; return 1; } # a token lives 60 s
    fi
  done
  wait
  if [ -s "$fails" ]; then
    REASON="create: $(wc -l < "$fails" | tr -d ' ') realm(s) not created (see scale-admin.log)"
    return 1
  fi
}

# warm_realms WANT: one discovery read per tenant realm, BATCH at a time, so each realm is loaded.
# Returns 1 with REASON "warm-up: <k> of <WANT> realms loaded" unless all WANT loaded.
warm_realms() {
  local want=$1 realm running=0 listed=0 loaded list=$WORK/warm.list failed=$WORK/warm.fail
  rm -f "$failed"; : > "$failed"
  sign_in_try || { REASON="warm-up: 0 of $want realms loaded (admin sign-in failed)"; return 1; }
  if ! admin GET "/admin/realms?briefRepresentation=true" | jq -r '.[] | select(.realm | startswith("t-")) | .realm' > "$list"; then
    REASON="warm-up: 0 of $want realms loaded (realm list failed)"; return 1
  fi
  while read -r realm; do
    [ -n "$realm" ] || continue
    listed=$((listed + 1))
    ( curl -sS -f --max-time 60 -o /dev/null "http://127.0.0.1:$PORT/realms/$realm/.well-known/openid-configuration" \
        2>>"$LOGS/scale-admin.log" || echo "$realm" >> "$failed" ) &
    running=$((running + 1))
    if [ "$running" -ge "$BATCH" ]; then wait; running=0; fi
  done < "$list"
  wait
  loaded=$((listed - $(wc -l < "$failed" | tr -d ' ')))
  if [ "$loaded" -ne "$want" ]; then
    REASON="warm-up: $loaded of $want realms loaded"; return 1
  fi
}

# restart_timed: restart keycloak; prints the seconds until /health/ready on the management port is 200.
# Returns 1 with REASON set if it never becomes ready within 600 s.
restart_timed() {
  local t0 t1 code
  t0=$(now)
  compose restart keycloak >> "$LOGS/scale-restart.log" 2>&1 || { REASON="docker compose restart keycloak failed"; return 1; }
  while :; do
    code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 2 "http://127.0.0.1:$MGMT/health/ready" 2>/dev/null)
    [ "$code" = 200 ] && break
    t1=$(now)
    if [ "$(awk -v a="$t0" -v b="$t1" 'BEGIN { print (b - a > 600) }')" = 1 ]; then
      REASON="keycloak not ready 600 s after a restart"; return 1
    fi
    sleep 0.5
  done
  t1=$(now)
  elapsed "$t0" "$t1"
}

# container_mib: the keycloak container's memory in MiB, from docker stats.
container_mib() {
  docker stats --no-stream --format '{{.MemUsage}}' "$KC_CID" | awk '{
    v = $1; n = v + 0
    if (v ~ /GiB$/) n *= 1024; else if (v ~ /KiB$/) n /= 1024; else if (v ~ /kB$/) n /= 1024; else if (v ~ /MiB$/) n = n; else n /= 1048576
    printf "%.0f\n", n }'
}
heap_mib() {
  curl -sS -f --max-time 30 "http://127.0.0.1:$MGMT/metrics" 2>>"$LOGS/scale-admin.log" \
    | awk '/^jvm_memory_used_bytes\{/ && /area="heap"/ { s += $NF } END { printf "%.0f\n", s / 1048576 }'
}
kc_restarts() { docker inspect -f '{{.RestartCount}}' "$KC_CID" 2>/dev/null || echo 0; }
# check_oom: 1 with REASON set when keycloak was OOM-killed, or restarted on its own since the count began.
check_oom() {
  local st rc
  st=$(docker inspect -f '{{.State.OOMKilled}} {{.RestartCount}}' "$KC_CID" 2>/dev/null) || { REASON="cannot inspect the keycloak container"; return 1; }
  rc=${st#* }
  if [ "${st%% *}" = true ]; then REASON="memory: keycloak was OOM-killed"; return 1; fi
  if [ "$rc" != "$RC0" ]; then REASON="memory: keycloak restarted on its own ($RC0 -> $rc)"; return 1; fi
}
# usable: Keycloak answers /health/ready and the admin API.
usable() {
  [ "$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 "http://127.0.0.1:$MGMT/health/ready" 2>/dev/null)" = 200 ] && sign_in_try
}

# --- up --------------------------------------------------------------------------------------------
echo "keycloak-scale: starting $PROJECT (production mode, 2 GiB) on port $PORT"
: > "$LOGS/scale-up.log"
compose up -d --wait --wait-timeout 300 postgres keycloak >> "$LOGS/scale-up.log" 2>&1 \
  || fail "the stack did not come up (see $LOGS/scale-up.log)"
KC_CID=$(compose ps -q keycloak)
[ -n "$KC_CID" ] || fail "no keycloak container"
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
NOT_MEASURED=""
write_result() {
  {
    echo "# Keycloak realm count"
    echo
    echo "- Date: $(date +%Y-%m-%d)"
    echo "- Keycloak: $KC_VERSION, production mode, container limit 2 GiB"
    echo "- Machine: $CPUS CPUs, Docker memory ${DOCKER_GIB} GiB"
    echo "- Provisioning: $PROBES overlay run(s) per count (--create-realm for a fresh tenant); start-up is the median of 3 restarts"
    echo "- Memory rule: the container is held to $MEM_LIMIT_MIB MiB, so a count fails if Keycloak was OOM-killed or restarted on its own during it, or if the reading is >= $MEM_FAIL_MIB MiB (95% of the limit)"
    echo "- Warm-up: every tenant realm's discovery document is read after the last restart; a count fails unless all of them load"
    echo
    echo "| realms | start-up s | memory MiB | heap MiB | provision median s | provision max s | result |"
    echo "|---|---|---|---|---|---|---|"
    cat "$ROWS"
    [ -z "$NOT_MEASURED" ] || { echo; echo "Not measured (Keycloak unusable after the failing count): $NOT_MEASURED"; }
    echo
    echo "Ceiling (R15: start-up <= $MAX_STARTUP s, provisioning <= $MAX_PROVISION s, the memory rule above): $CEILING"
  } > "$RESULT"
}

# run_steps N: the measurement of one count; sets C_* as it goes; 1 with REASON set on the first failing step.
run_steps() {
  local n=$1 have t0 t1 k pid p0 p1 r
  RC0=$(kc_restarts)
  have=$(tenant_realm_count) || { REASON="cannot count the realms"; return 1; }
  t0=$(now)
  if [ "$have" -lt "$n" ]; then create_realms "$have" "$n" || return 1; fi
  t1=$(now)
  echo "keycloak-scale: $n realms ready ($((n - have)) created in $(elapsed "$t0" "$t1") s)"
  have=$(tenant_realm_count) || { REASON="cannot count the realms"; return 1; }
  [ "$have" = "$n" ] || { REASON="Keycloak holds $have tenant realms, expected $n"; return 1; }

  # provisioning: real overlay runs for fresh tenants; each probe realm goes again, so the count stays n
  : > "$WORK/prov.txt"
  k=1
  while [ "$k" -le "$PROBES" ]; do
    pid="p${n}x${k}"
    p0=$(now)
    if ! overlay_tenant "$pid" "$LOGS/scale-probe-$n-$k.log"; then
      sign_in_try && admin DELETE "/admin/realms/t-$pid" >/dev/null
      REASON="provisioning probe $k failed (see scale-probe-$n-$k.log)"; return 1
    fi
    p1=$(now)
    elapsed "$p0" "$p1" >> "$WORK/prov.txt"; echo >> "$WORK/prov.txt"
    sign_in_try && admin DELETE "/admin/realms/t-$pid" >/dev/null || { REASON="cannot delete probe realm t-$pid"; return 1; }
    k=$((k + 1))
  done
  grep -v '^$' "$WORK/prov.txt" > "$WORK/prov.clean"
  C_PROV_MED=$(median < "$WORK/prov.clean")
  C_PROV_MAX=$(maximum < "$WORK/prov.clean")

  # start-up: three restarts, the median
  : > "$WORK/start.txt"
  for r in 1 2 3; do
    restart_timed >> "$WORK/start.txt" || return 1
    echo >> "$WORK/start.txt"
    check_oom || return 1
  done
  grep -v '^$' "$WORK/start.txt" > "$WORK/start.clean"
  C_STARTUP=$(median < "$WORK/start.clean")

  # memory: after the last restart, every realm read once, then docker stats and the heap
  warm_realms "$n" || return 1
  C_MEM=$(container_mib)
  C_HEAP=$(heap_mib)
  check_oom || return 1
  # An empty reading is not 0: awk would pass it under every limit.
  case $C_MEM in ''|0|*[!0-9]*) REASON="cannot read container memory (docker stats gave '$C_MEM')"; return 1 ;; esac
  case $C_HEAP in ''|0|*[!0-9]*) REASON="cannot read heap (metrics gave '$C_HEAP')"; return 1 ;; esac
}

for N in $(echo "$COUNTS" | tr ',' ' '); do
  C_STARTUP=-; C_MEM=-; C_HEAP=-; C_PROV_MED=-; C_PROV_MAX=-
  REASON=""
  if run_steps "$N"; then
    # R15 thresholds, then the memory rule (>= 95% of the limit)
    if [ "$(awk -v s="$C_STARTUP" -v lim="$MAX_STARTUP" 'BEGIN { print (s > lim) }')" = 1 ]; then
      REASON="start-up $C_STARTUP s > $MAX_STARTUP s"
    elif [ "$(awk -v m="$C_MEM" -v lim="$MEM_FAIL_MIB" 'BEGIN { print (m >= lim) }')" = 1 ]; then
      REASON="memory $C_MEM MiB >= $MEM_FAIL_MIB MiB (95% of the $MEM_LIMIT_MIB MiB limit)"
    elif [ "$(awk -v p="$C_PROV_MAX" -v lim="$MAX_PROVISION" 'BEGIN { print (p > lim) }')" = 1 ]; then
      REASON="provisioning max $C_PROV_MAX s > $MAX_PROVISION s"
    fi
  fi
  if [ -z "$REASON" ]; then
    RESULT_CELL=pass
    CEILING=$N
    echo "ok   keycloak realms=$N startup=${C_STARTUP}s memory=${C_MEM}MiB provision=${C_PROV_MED}s"
  else
    RESULT_CELL="fail: $REASON"
    echo "fail keycloak realms=$N: $REASON"
  fi
  echo "| $N | $C_STARTUP | $C_MEM | $C_HEAP | $C_PROV_MED | $C_PROV_MAX | $RESULT_CELL |" >> "$ROWS"
  write_result
  if [ -n "$REASON" ] && ! usable; then
    # the stack is gone (OOM-killed, never ready): later counts cannot be measured
    after=0
    for m in $(echo "$COUNTS" | tr ',' ' '); do
      if [ "$m" -gt "$N" ]; then NOT_MEASURED="${NOT_MEASURED:+$NOT_MEASURED, }$m"; after=1; fi
    done
    echo "keycloak-scale: keycloak is not usable after the failing count $N; no further counts"
    break
  fi
done

write_result
echo "ceiling $CEILING"
echo "results: $RESULT"
