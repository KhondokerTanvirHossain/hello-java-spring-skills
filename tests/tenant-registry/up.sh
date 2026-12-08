#!/usr/bin/env bash
# The tenant registry's smoke (scripts/build-tenant-registry.sh --up): the registry image against a real Keycloak, Kafka and
# two Postgres databases, from a new tenant to its complete removal, through the registry's own API.
#
# Environment (set by the build script): REGISTRY_IMAGE (the image to run), REGISTRY_COMPOSE (the copy's compose.yml),
# SMOKE_PROJECT (the compose project, default elioo-tenant-registry-smoke). Prints "== <step>" lines; a failure prints
# "FAIL <step>: <why>" and exits 1. Everything it made (containers, network, volumes) is removed at the end, on failure too.
# The passwords below are throw-away values for these containers; they are made here and never leave the machine.
#
# The platform-admin token: the smoke makes a user in the shared realm demo, gives it the realm role platform-admin, and
# signs it in through demo-api-conformance, the overlay's own test client (direct grants on, the audience scope demo-api
# as a default scope), so the token carries aud demo-api = REGISTRY_JWT_AUDIENCE and realm_access.roles platform-admin.
# Keycloak's hostname is fixed to http://keycloak:8080, so every token's issuer is the one the registry verifies, whether
# the token is asked for from the host (here) or from inside the network.

set -u -o pipefail

IMAGE=${REGISTRY_IMAGE:?REGISTRY_IMAGE is not set}
COMPOSE_FILE=${REGISTRY_COMPOSE:?REGISTRY_COMPOSE is not set}
PROJECT=${SMOKE_PROJECT:-elioo-tenant-registry-smoke}
STEP=start
step() { STEP=$1; echo "== $1"; }
die() { echo "FAIL $STEP: $1"; exit 1; }

for tool in docker curl jq python3 openssl; do
  command -v "$tool" >/dev/null 2>&1 || die "$tool is not installed"
done
docker image inspect "$IMAGE" >/dev/null 2>&1 || die "no image $IMAGE"
[ -f "$COMPOSE_FILE" ] || die "no compose file $COMPOSE_FILE"

TMP=$(mktemp -d)
free_port() { python3 -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])'; }
export REGISTRY_IMAGE=$IMAGE
REGISTRY_PORT=$(free_port)
KEYCLOAK_PORT=$(free_port)
export REGISTRY_PORT KEYCLOAK_PORT
export REGISTRY_STEP_POLL=1s
# Throw-away secrets, made for this run.
KC_ADMIN_USER=admin
KC_ADMIN_PASSWORD=$(openssl rand -hex 12)
TEST_USER_PASSWORD="Smoke-$(openssl rand -hex 8)-Aa1!"
export KC_ADMIN_USER KC_ADMIN_PASSWORD TEST_USER_PASSWORD
export REGISTRY_KEYCLOAK_ADMIN_PASSWORD=$KC_ADMIN_PASSWORD
REGISTRY_CONSOLE_CLIENT_SECRET=$(openssl rand -hex 16)
REGISTRY_GATEWAY_CLIENT_SECRET=$(openssl rand -hex 16)
export REGISTRY_CONSOLE_CLIENT_SECRET REGISTRY_GATEWAY_CLIENT_SECRET

KC=http://127.0.0.1:$KEYCLOAK_PORT
API=http://127.0.0.1:$REGISTRY_PORT
dc() { docker compose -p "$PROJECT" -f "$COMPOSE_FILE" "$@"; }

cleanup() {
  local code=$?
  if [ "$code" -ne 0 ]; then
    echo "--- registry log (last lines)"
    dc logs --no-color --tail 60 registry 2>&1 | tail -60
  fi
  dc down -v --remove-orphans >/dev/null 2>&1
  rm -rf "$TMP"
  exit "$code"
}
trap cleanup EXIT

# --- helpers ----------------------------------------------------------------------------------------------
# until_ok SECONDS DESCRIPTION COMMAND...: runs the command every 2 s until it succeeds.
until_ok() {
  local limit=$1 what=$2 waited=0
  shift 2
  until "$@" >/dev/null 2>&1; do
    waited=$((waited + 2))
    [ "$waited" -lt "$limit" ] || die "$what did not happen within ${limit}s"
    sleep 2
  done
}

# form_post URL: posts the form on stdin (never in an argument list) and prints the body.
form_post() {
  curl -sS -X POST -H 'Content-Type: application/x-www-form-urlencoded' --data @- "$1"
}

keycloak_admin_token() {
  printf 'grant_type=password&client_id=admin-cli&username=%s&password=%s' "$KC_ADMIN_USER" "$KC_ADMIN_PASSWORD" \
    | form_post "$KC/realms/master/protocol/openid-connect/token" | jq -r '.access_token // empty'
}

# kc_admin METHOD PATH [JSON]: one call of Keycloak's admin API; the body goes to $TMP/kc.out, the status is printed.
kc_admin() {
  local method=$1 path=$2 token
  token=$(keycloak_admin_token)
  [ -n "$token" ] || die "no Keycloak admin token"
  if [ $# -ge 3 ]; then
    printf '%s' "$3" | curl -sS -o "$TMP/kc.out" -w '%{http_code}' -X "$method" -H "Authorization: Bearer $token" \
      -H 'Content-Type: application/json' --data @- "$KC/admin/realms$path"
  else
    curl -sS -o "$TMP/kc.out" -w '%{http_code}' -X "$method" -H "Authorization: Bearer $token" "$KC/admin/realms$path"
  fi
}

# platform_admin_token: a fresh token (they live 5 minutes) of the smoke's platform-admin.
platform_admin_token() {
  printf 'grant_type=password&client_id=demo-api-conformance&client_secret=%s&username=smoke-admin&password=%s&scope=openid' \
    "$CONFORMANCE_SECRET" "$TEST_USER_PASSWORD" | form_post "$KC/realms/demo/protocol/openid-connect/token" | jq -r '.access_token // empty'
}

claims() { jq -R 'split(".")[1] | gsub("-"; "+") | gsub("_"; "/") | @base64d | fromjson' <<<"$1"; }

# api METHOD PATH [JSON]: the registry's API as the platform-admin; the body goes to $TMP/api.out, the status is printed.
api() {
  local method=$1 path=$2 token
  token=$(platform_admin_token)
  [ -n "$token" ] || die "no platform-admin token"
  if [ $# -ge 3 ]; then
    printf '%s' "$3" | curl -sS -o "$TMP/api.out" -w '%{http_code}' -X "$method" -H "Authorization: Bearer $token" \
      -H 'Content-Type: application/json' --data @- "$API$path"
  else
    curl -sS -o "$TMP/api.out" -w '%{http_code}' -X "$method" -H "Authorization: Bearer $token" "$API$path"
  fi
}

tenant_status() { api GET /api/tenants/smoke-a >/dev/null && jq -r '.data.tenant.status // empty' "$TMP/api.out"; }
step_state() { api GET /api/tenants/smoke-a >/dev/null && jq -r --arg s "$1" '[.data.steps[] | select(.step == $s)][0].state // empty' "$TMP/api.out"; }
tenant_is() { [ "$(tenant_status)" = "$1" ]; }
step_is() { [ "$(step_state "$1")" = "$2" ]; }
schemas() {
  dc exec -T context-postgres psql -U postgres -d clinic -Atc "SELECT count(*) FROM pg_namespace WHERE nspname = 't_smoke_a'" | tr -d '[:space:]'
}
http_status() { curl -sS -o /dev/null -w '%{http_code}' "$1"; }

# last_record_status: the status in the last record of platform.tenant.v1 whose key is smoke-a.
last_record_status() {
  dc exec -T kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server kafka:9092 --topic platform.tenant.v1 \
    --from-beginning --timeout-ms 10000 --property print.key=true --property key.separator='|' 2>/dev/null \
    | grep '^smoke-a|' | tail -1 | cut -d'|' -f2- | jq -r '.status // empty'
}
last_record_is() { [ "$(last_record_status)" = "$1" ]; }

# --- 1: the stack, and the shared realm demo through the overlay ------------------------------------------
step "stack up: databases, Kafka, Keycloak"
dc up -d --wait registry-postgres context-postgres kafka keycloak >/dev/null || die "the stack did not come up"

step "shared realm demo through the overlay (TENANCY=shared-realm, REGISTRY_CONSOLE_*)"
[ "$(kc_admin POST "" '{"realm":"demo","enabled":true}')" = 201 ] || die "realm demo was not created"
cat > "$TMP/shared.env" <<ENV
KC_URL=http://keycloak:8080
KC_REALM=demo
KC_ADMIN_REALM=master
SYSTEM_AUDIENCE=demo-api
ROLES=patient,doctor,admin
GATEWAY_CLIENT_ID=demo-gateway
GATEWAY_BASE_URL=http://localhost:8080
MOBILE_CLIENT_ID=demo-mobile
MOBILE_REDIRECT_URIS=com.example.demo:/oauth2redirect
ENVIRONMENT=dev
TENANCY=shared-realm
REGISTRY_CONSOLE_CLIENT_ID=demo-registry
REGISTRY_CONSOLE_BASE_URL=http://localhost:$REGISTRY_PORT
ENV
chmod 644 "$TMP/shared.env"
# The overlay runs from the registry image itself: its apply-overlay.sh, kcadm.sh and jq are what the service uses.
dc run --rm --no-deps -T -v "$TMP/shared.env:/work/shared.env:ro" -e KC_ADMIN_USER -e KC_ADMIN_PASSWORD -e TEST_USER_PASSWORD \
  --entrypoint bash registry /opt/overlay/apply-overlay.sh --env /work/shared.env --test-client >"$TMP/overlay.out" 2>&1 \
  || { tail -15 "$TMP/overlay.out"; die "the overlay failed"; }
grep -q '^created client demo-registry$' "$TMP/overlay.out" || die "the overlay made no registry console client"
grep -q '^created role platform-admin$' "$TMP/overlay.out" || die "the overlay made no platform-admin role"

step "registry up"
dc up -d registry >/dev/null || die "the registry did not start"
until_ok 180 "the registry's health" curl -fsS "$API/actuator/health"

# --- 2: a platform-admin token -----------------------------------------------------------------------------
step "platform-admin token for an admin user, made through the admin API"
user='{"username":"smoke-admin","enabled":true,"emailVerified":true,"email":"smoke-admin@example.org","firstName":"Smoke","lastName":"Admin","credentials":[{"type":"password","value":"'"$TEST_USER_PASSWORD"'","temporary":false}]}'
code=$(kc_admin POST /demo/users "$user")
[ "$code" = 201 ] || [ "$code" = 409 ] || die "the admin user was not made (HTTP $code)"
[ "$(kc_admin GET '/demo/users?username=smoke-admin&exact=true')" = 200 ] || die "the admin user cannot be read"
user_id=$(jq -r '.[0].id' "$TMP/kc.out")
[ "$(kc_admin GET /demo/roles/platform-admin)" = 200 ] || die "no platform-admin role"
role=$(jq -c '[{id, name}]' "$TMP/kc.out")
[ "$(kc_admin POST "/demo/users/$user_id/role-mappings/realm" "$role")" = 204 ] || die "the role was not given"
[ "$(kc_admin GET '/demo/clients?clientId=demo-api-conformance')" = 200 ] || die "no test client"
client_id=$(jq -r '.[0].id' "$TMP/kc.out")
[ "$(kc_admin GET "/demo/clients/$client_id/client-secret")" = 200 ] || die "no test client secret"
CONFORMANCE_SECRET=$(jq -r '.value' "$TMP/kc.out")
token=$(platform_admin_token)
[ -n "$token" ] || die "Keycloak gave no token"
claims "$token" | jq -e '(.aud | (if type == "array" then . else [.] end) | index("demo-api")) != null
  and (.realm_access.roles | index("platform-admin")) != null' >/dev/null \
  || die "the token lacks aud demo-api or the role platform-admin"
[ "$(api GET /api/tenants)" = 200 ] || die "the API refused the platform-admin token"
code=$(curl -sS -o /dev/null -w '%{http_code}' "$API/api/tenants")
[ "$code" = 401 ] || die "the API answered $code without a token, not 401"

# --- 3: create ---------------------------------------------------------------------------------------------
step "create smoke-a (realm, api-client): 201"
tenant='{"id":"smoke-a","name":"Smoke A","modes":["realm","api-client"],"firstAdmin":{"username":"admin-smoke-a","email":"admin@smoke-a.example.org"},"apiClient":{"auth":"client-secret"}}'
code=$(api POST /api/tenants "$tenant")
[ "$code" = 201 ] || { cat "$TMP/api.out"; die "create answered $code, not 201"; }

# --- 4: migrate waits --------------------------------------------------------------------------------------
step "the migrate step is waiting"
until_ok 240 "the migrate step waiting" step_is migrate waiting

# --- 5: the migrator reports ---------------------------------------------------------------------------------
step "a succeeded report from appointment/clinic, then active"
report='{"tenantId":"smoke-a","service":"appointment","context":"clinic","status":"succeeded","error":null,"at":"'"$(date -u +%Y-%m-%dT%H:%M:%SZ)"'"}'
printf '%s\n' "$report" | dc exec -T kafka /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server kafka:9092 \
  --topic platform.tenant-migration.v1 >/dev/null 2>&1 || die "the report was not sent"
until_ok 180 "the tenant active" tenant_is active
[ "$(schemas)" = 1 ] || die "schema t_smoke_a is not in the context database"

# --- 6: a credential ---------------------------------------------------------------------------------------
step "credential: a secret, and a client-credentials token with tenant_id=smoke-a"
code=$(api POST /api/tenants/smoke-a/credential)
[ "$code" = 200 ] || die "credential answered $code, not 200"
secret=$(jq -r '.data.clientSecret // empty' "$TMP/api.out")
[ -n "$secret" ] || die "the credential answer holds no secret"
tenant_token=$(printf 'grant_type=client_credentials&client_id=api-smoke-a&client_secret=%s' "$secret" \
  | form_post "$KC/realms/t-smoke-a/protocol/openid-connect/token" | jq -r '.access_token // empty')
[ -n "$tenant_token" ] || die "realm t-smoke-a gave no client-credentials token"
claims "$tenant_token" | jq -e '.tenant_id == "smoke-a"' >/dev/null || die "the token does not hold tenant_id=smoke-a"
[ "$(http_status "$KC/realms/t-smoke-a/.well-known/openid-configuration")" = 200 ] || die "realm t-smoke-a is not there"

# --- 7: suspend --------------------------------------------------------------------------------------------
step "suspend; platform.tenant.v1's last record for smoke-a says suspended"
code=$(api POST /api/tenants/smoke-a/suspend '{"reason":"smoke"}')
[ "$code" = 200 ] || die "suspend answered $code, not 200"
until_ok 120 "the last platform.tenant.v1 record suspended" last_record_is suspended

# --- 8: offboard -------------------------------------------------------------------------------------------
step "offboard (exportRequired=false, graceDays=0): removed, schema gone, realm 404"
code=$(api PATCH /api/tenants/smoke-a '{"offboarding":{"exportRequired":false,"graceDays":0}}')
[ "$code" = 200 ] || { cat "$TMP/api.out"; die "the policy PATCH answered $code, not 200"; }
code=$(api POST /api/tenants/smoke-a/offboard)
[ "$code" = 200 ] || { cat "$TMP/api.out"; die "offboard answered $code, not 200"; }
until_ok 240 "the tenant removed" tenant_is removed
[ "$(schemas)" = 0 ] || die "schema t_smoke_a is still in the context database"
[ "$(http_status "$KC/realms/t-smoke-a/.well-known/openid-configuration")" = 404 ] || die "realm t-smoke-a still answers"

echo "smoke: ok"
