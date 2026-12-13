#!/usr/bin/env bash
# Proof harness for the Keycloak overlay (skills/elioo-java-style/platform/keycloak).
#
# Starts a local Keycloak 26.8.2 with Postgres from platform/keycloak/compose.yml, runs the
# overlay and the conformance check against it step by step, and tears the stack down again.
#
# Usage: bash scripts/build-keycloak-overlay.sh [--keep]
#   --keep    leave the stack up afterwards, for debugging (docker compose ... down -v to remove)
# Logs: build/keycloak-logs/<step>.log.
# Exit 0 on success; otherwise "FAIL keycloak: <reason>" and the log path, exit 1; usage errors
# exit 2.
#
# BSD/macOS compatible; needs Docker with Compose v2, curl, jq and openssl.

set -u -o pipefail
cd "$(dirname "$0")/.." || exit 2
REPO=$PWD
KC_DIR=skills/elioo-java-style/platform/keycloak
PORT=${KEYCLOAK_PORT:-18080}
NET=elioo-keycloak_default
LOGS=$REPO/build/keycloak-logs

KEEP=0
usage() { echo "usage: $0 [--keep]" >&2; exit 2; }
while [ $# -gt 0 ]; do
  case $1 in
    --keep) KEEP=1; shift ;;
    *) usage ;;
  esac
done

mkdir -p "$LOGS"
for tool in docker curl jq openssl; do
  command -v "$tool" >/dev/null 2>&1 || { echo "FAIL keycloak: $tool is not installed"; exit 1; }
done

# A test password, generated once per run; it never reaches a file or a command line.
TEST_PW=$(openssl rand -hex 12)

compose() { docker compose -f "$KC_DIR/compose.yml" "$@"; }

cleanup() {
  [ "$KEEP" = 1 ] && return 0
  compose down -v >/dev/null 2>&1
  return 0
}
trap cleanup EXIT

pass() { echo "ok   keycloak $1${2:+ ($2)}"; }
fail() { echo "FAIL keycloak: $1"; echo "      logs: $LOGS"; exit 1; }

# --- admin API -----------------------------------------------------------------------
ADMIN_TOKEN=""
ADMIN_TOKEN_AT=0

# Signs in as the local master admin; the password goes to curl on stdin. The token is reused
# for 30 s: the master realm's access tokens live 60 s, and overlay runs sit between admin calls.
admin_token() {
  if [ -n "$ADMIN_TOKEN" ] && [ $(( $(date +%s) - ADMIN_TOKEN_AT )) -lt 30 ]; then return 0; fi
  local body
  body=$(printf 'url = "http://127.0.0.1:%s/realms/master/protocol/openid-connect/token"\ndata = "grant_type=password&client_id=admin-cli&username=admin&password=admin"\n' "$PORT" \
    | curl -sS -f -K -) || fail "cannot sign in as the master admin"
  ADMIN_TOKEN=$(printf '%s' "$body" | jq -r .access_token)
  if [ -z "$ADMIN_TOKEN" ] || [ "$ADMIN_TOKEN" = null ]; then fail "the master admin token is empty"; fi
  ADMIN_TOKEN_AT=$(date +%s)
}

# admin_api METHOD PATH [JSON_FILE]: PATH is the full admin path (/admin/realms/...); prints the
# response body; fails on HTTP >= 400. A 401 (a token that went stale) signs in again and retries
# once.
admin_api() {
  local method=$1 path=$2 file=${3:-} out code rc attempt
  out=$(mktemp)
  for attempt in 1 2; do
    admin_token
    code=$({
      printf 'url = "http://127.0.0.1:%s%s"\n' "$PORT" "$path"
      printf 'request = "%s"\n' "$method"
      printf 'header = "Authorization: Bearer %s"\n' "$ADMIN_TOKEN"
      printf 'header = "Content-Type: application/json"\n'
      if [ -n "$file" ]; then printf 'data-binary = "@%s"\n' "$file"; fi
    } | curl -sS -o "$out" -w '%{http_code}' -K - 2>>"$LOGS/admin-api.log")
    rc=$?
    if [ "$rc" -ne 0 ]; then
      rm -f "$out"
      fail "admin API $method $path: curl failed (exit $rc)"
    fi
    if [ "$code" != 401 ] || [ "$attempt" = 2 ]; then break; fi
    ADMIN_TOKEN=""
  done
  case $code in
    2??|3??) ;;
    *) cp "$out" "$LOGS/admin-api.log"; rm -f "$out"
       fail "admin API $method $path answered HTTP ${code:-none}" ;;
  esac
  cat "$out"; rm -f "$out"
}

# admin_do METHOD PATH [JSON_FILE]: admin_api for its effect; the body is dropped, a FAIL is shown.
# Sign-in happens here, in this shell, so the token is cached between calls.
admin_do() {
  local out
  admin_token
  out=$(admin_api "$@") || { printf '%s\n' "$out"; exit 1; }
}

# expect_admin PATH JQ_FILTER WHAT: GET the path and require the jq filter to hold.
expect_admin() {
  local body
  admin_token
  body=$(admin_api GET "$1") || { printf '%s\n' "$body"; exit 1; }
  printf '%s' "$body" | jq -e "$2" >/dev/null 2>&1 || fail "$3"
}

# --- overlay and conformance runs ------------------------------------------------------
# run_overlay STEP EXIT [VAR=val ...] -- [overlay args]: runs in the compose network. EXIT "any"
# does not assert the exit code.
run_overlay() {
  local step=$1 want=$2 got; shift 2
  local vars=()
  while [ $# -gt 0 ] && [ "$1" != -- ]; do vars+=("$1"); shift; done
  [ $# -gt 0 ] && shift
  env KC_URL=http://keycloak:8080 KC_DOCKER_NETWORK=$NET KC_ADMIN_USER=admin KC_ADMIN_PASSWORD=admin \
    TEST_USER_PASSWORD="$TEST_PW" ${vars[@]+"${vars[@]}"} \
    bash "$KC_DIR/apply-overlay.sh" --env "$KC_DIR/demo.env" "$@" > "$LOGS/$step.log" 2>&1
  got=$?
  [ "$want" = any ] || [ "$got" = "$want" ] || fail "$step: overlay exited $got, expected $want"
}

# run_conformance STEP EXIT [VAR=val ...] -- [conformance args]: runs from the host. EXIT "any"
# does not assert the exit code.
run_conformance() {
  local step=$1 want=$2 got; shift 2
  local vars=()
  while [ $# -gt 0 ] && [ "$1" != -- ]; do vars+=("$1"); shift; done
  [ $# -gt 0 ] && shift
  env KC_URL="http://127.0.0.1:$PORT" KC_ADMIN_USER=admin KC_ADMIN_PASSWORD=admin \
    TEST_USER_PASSWORD="$TEST_PW" ${vars[@]+"${vars[@]}"} \
    bash "$KC_DIR/conformance.sh" --env "$KC_DIR/demo.env" "$@" > "$LOGS/$step.log" 2>&1
  got=$?
  [ "$want" = any ] || [ "$got" = "$want" ] || fail "$step: conformance exited $got, expected $want"
}

expect_line() {
  grep -Eq -- "$2" "$LOGS/$1.log" || fail "$1: no line matches $2"
}
expect_no_line() {
  ! grep -Eq -- "$2" "$LOGS/$1.log" || fail "$1: a line matches $2"
}

# --- step: up ----------------------------------------------------------------------------
[ -f "$KC_DIR/compose.yml" ] || fail "$KC_DIR/compose.yml is missing"
compose up -d --wait --wait-timeout 240 postgres keycloak > "$LOGS/up.log" 2>&1 \
  || fail "the stack did not come up (see $LOGS/up.log)"
curl -fsS "127.0.0.1:$PORT/realms/demo/.well-known/openid-configuration" 2>>"$LOGS/up.log" \
  | jq -e .issuer >/dev/null 2>>"$LOGS/up.log" || fail "realm demo is not served"
pass up "realm demo"

# --- step: team-realm ---------------------------------------------------------------------
# A Keycloak team's realm: a role in another case, and another system's realm next door.
printf '{"name": "Patient"}' > "$LOGS/role-patient.json"
admin_do POST /admin/realms/demo/roles "$LOGS/role-patient.json"
admin_do POST /admin/realms "$REPO/tests/keycloak/realm-other.json"
admin_do POST /admin/realms/demo/clients "$REPO/tests/keycloak/team-gateway-client.json"
admin_do POST /admin/realms "$REPO/tests/keycloak/realm-strict.json"
# A User Profile that requires a mobile attribute: a bare test user would fail on it.
admin_api GET /admin/realms/demo/users/profile \
  | jq '.attributes += [{"name": "mobile", "displayName": "Mobile", "required": {"roles": ["user"]}, "permissions": {"view": ["admin", "user"], "edit": ["admin", "user"]}}]' \
  > "$LOGS/user-profile.json" || fail "team-realm: cannot read the User Profile of demo"
admin_do PUT /admin/realms/demo/users/profile "$LOGS/user-profile.json"
pass team-realm "role Patient, realms demo-other and demo-strict, client demo-gateway, a required mobile attribute"

# --- step: refuse-unreachable (Review Focus 4) ----------------------------------------------
run_overlay refuse-unreachable 1 KC_URL=http://127.0.0.1:9 KC_DOCKER_NETWORK= --
expect_line refuse-unreachable '^FAIL overlay: cannot sign in to http://127.0.0.1:9'
expect_no_line refuse-unreachable '^overlay: '
pass refuse-unreachable

# --- step: refuse-missing-realm -------------------------------------------------------------
run_overlay refuse-missing-realm 1 KC_REALM=nope --
expect_line refuse-missing-realm "realm 'nope' not found"
pass refuse-missing-realm

# --- step: refuse-secret-in-env (Review Focus 2) --------------------------------------------
{ cat "$KC_DIR/demo.env"; echo "KC_ADMIN_PASSWORD=hunter2hunter2"; } > "$LOGS/secret.env"
run_overlay refuse-secret-in-env 2 -- --env "$LOGS/secret.env"
expect_line refuse-secret-in-env 'KC_ADMIN_PASSWORD'
expect_no_line refuse-secret-in-env 'hunter2'
{ cat "$KC_DIR/demo.env"; echo "GATEWAY_CLIENT_SECRET=x"; } > "$LOGS/secret.env"
run_overlay refuse-secret-in-env 2 -- --env "$LOGS/secret.env"
expect_line refuse-secret-in-env 'GATEWAY_CLIENT_SECRET'
expect_no_line refuse-secret-in-env '=x'
pass refuse-secret-in-env

# --- step: refuse-other-system --------------------------------------------------------------
run_overlay refuse-other-system 1 KC_REALM=demo-other --
expect_line refuse-other-system "'other-api-audience'"
expect_admin /admin/realms/demo-other/roles 'map(.name) | index("doctor") == null' "demo-other was changed"
pass refuse-other-system

# --- step: refuse-prod-test-client ----------------------------------------------------------
# The refusal comes before any call: the unreachable KC_URL is never tried.
run_overlay refuse-prod-test-client 2 ENVIRONMENT=prod KC_URL=http://127.0.0.1:9 KC_DOCKER_NETWORK= -- --test-client
expect_line refuse-prod-test-client 'refused when ENVIRONMENT=prod'
expect_no_line refuse-prod-test-client 'cannot sign in'
pass refuse-prod-test-client

# --- steps: run-1, run-2 and crlf (Review Focus 3) ------------------------------------------
# run-1 is the compose one-shot; the test password reaches it through the environment only.
TEAM_ROLES=" Patient , doctor,admin"
TEST_USER_PASSWORD=$TEST_PW compose --profile overlay run --rm -T --build overlay > "$LOGS/run-1.log" 2>&1
got=$?
[ "$got" = 0 ] || fail "run-1: the overlay one-shot exited $got, expected 0"
expect_line run-1 '^overlay: [1-9][0-9]* changes$'
expect_line run-1 '^kept role Patient \(matches patient regardless of case\)$'
expect_line run-1 '^created client-scope demo-api-audience$'
expect_line run-1 '^changed client demo-gateway: directAccessGrantsEnabled true -> false$'
expect_line run-1 '^added client demo-gateway: redirectUris http://localhost:8080/login/oauth2/code/keycloak$'
expect_line run-1 '^created client demo-mobile$'
expect_line run-1 '^created role auditor$'
expect_line run-1 '^created client demo-audit$'
expect_line run-1 '^secret: the audit console client secret'
expect_line run-1 '^changed realm demo: revokeRefreshToken false -> true$'
expect_line run-1 '^changed realm demo: bruteForceProtected false -> true$'
expect_line run-1 '^changed realm demo: failureFactor [0-9]+ -> 5$'
expect_line run-1 '^changed realm demo: passwordPolicy \(none\) -> length\(12\) and notUsername and notEmail and passwordHistory\(3\)$'
expect_line run-1 '^created client demo-api-conformance$'
expect_line run-1 '^created user conformance-user$'
pass run-1 "$(grep -E '^overlay: ' "$LOGS/run-1.log")"

run_overlay run-2 0 ROLES="$TEAM_ROLES" -- --test-client
expect_line run-2 '^overlay: 0 changes$'
pass run-2 "overlay: 0 changes"

sed "s/\$/$(printf '\r')/" "$KC_DIR/demo.env" > "$LOGS/crlf.env"
run_overlay crlf 0 ROLES="$TEAM_ROLES" -- --env "$LOGS/crlf.env"
expect_line crlf '^overlay: 0 changes$'
pass crlf "CRLF env file, 0 changes"

# --- step: realm-state ----------------------------------------------------------------------
expect_admin /admin/realms/demo/roles \
  'map(.name) | (index("doctor") != null and index("admin") != null and index("patient") == null)' \
  "realm demo roles are not Patient, doctor and admin"
expect_admin /admin/realms/demo/default-default-client-scopes \
  'map(.name) | (index("basic") != null and index("roles") != null and index("demo-api-audience") != null)' \
  "basic, roles and demo-api-audience are not all realm default scopes"
expect_admin /admin/realms/demo/client-scopes \
  'any(.[] | select(.name == "demo-api-audience") | .protocolMappers[]; .protocolMapper == "oidc-audience-mapper"
     and .config["included.custom.audience"] == "demo-api" and .config["introspection.token.claim"] == "true")' \
  "the demo-api-audience mapper is not set for demo-api with introspection"
# The gateway client in aud too: Keycloak 26 introspects only for a client in the token's audience.
expect_admin /admin/realms/demo/client-scopes \
  'any(.[] | select(.name == "demo-api-audience") | .protocolMappers[]; .protocolMapper == "oidc-audience-mapper"
     and .config["included.client.audience"] == "demo-gateway" and .config["access.token.claim"] == "true")' \
  "the demo-api-audience scope has no audience mapper for the client demo-gateway"
pass realm-state

# --- step: test-client-state ------------------------------------------------------------------
# The test client uses the built-in direct grant flow through its own override; the realm's
# binding is left as it was. The test user is complete for the realm's User Profile.
flow=$(admin_api GET /admin/realms/demo/authentication/flows \
  | jq -r 'first(.[] | select(.alias == "direct grant" and .builtIn) | .id) // empty')
[ -n "$flow" ] || fail "test-client-state: realm demo has no built-in direct grant flow"
expect_admin "/admin/realms/demo/clients?clientId=demo-api-conformance" \
  ".[0] | (.publicClient == false and .directAccessGrantsEnabled == true and .standardFlowEnabled == false
       and .authenticationFlowBindingOverrides.direct_grant == \"$flow\")" \
  "demo-api-conformance is not a confidential direct-grant client bound to the built-in direct grant flow"
uuid=$(admin_api GET "/admin/realms/demo/clients?clientId=demo-api-conformance" | jq -r '.[0].id')
expect_admin "/admin/realms/demo/clients/$uuid/default-client-scopes" \
  'map(.name) | (index("demo-api-audience") != null and index("basic") != null and index("roles") != null)' \
  "demo-api-conformance lacks demo-api-audience, basic or roles as default scopes"
expect_admin /admin/realms/demo '.directGrantFlow == "direct grant"' "realm demo's direct grant binding was changed"
expect_admin "/admin/realms/demo/users?username=conformance-user&exact=true" \
  '.[0] | (.enabled == true and .emailVerified == true and .requiredActions == []
       and .attributes.mobile == ["01700000000"])' \
  "conformance-user is not enabled and verified, with no required actions and mobile 01700000000"
user=$(admin_api GET "/admin/realms/demo/users?username=conformance-user&exact=true" | jq -r '.[0].id')
expect_admin "/admin/realms/demo/users/$user/role-mappings/realm" 'map(.name) | index("doctor") != null' \
  "conformance-user lacks realm role doctor"
pass test-client-state

# --- step: short-password ---------------------------------------------------------------------
# A password the realm's policy (length(12), set by run-1) refuses: the user created in this run is
# deleted again, so no later run keeps a user without a password. A fresh username leaves
# conformance-user alone.
run_overlay short-password 1 TEST_USERNAME=short-pw-user TEST_USER_PASSWORD=short1 -- --test-client
expect_line short-password '^FAIL overlay: set the password of user short-pw-user: .*the user was deleted again$'
expect_no_line short-password '^created user short-pw-user$'
expect_no_line short-password 'short1'
expect_admin "/admin/realms/demo/users?username=short-pw-user&exact=true" 'length == 0' \
  "short-pw-user still exists after its password was refused"
pass short-password "user deleted again"

# --- step: team-gateway-client (Review Focus 1) -----------------------------------------------
# The team's gateway client keeps its URI and attribute; ours is added; direct grants go off.
expect_admin "/admin/realms/demo/clients?clientId=demo-gateway" \
  '.[0] | (.redirectUris | (index("https://team.example/callback") != null
       and index("http://localhost:8080/login/oauth2/code/keycloak") != null))' \
  "demo-gateway does not hold both redirect URIs"
expect_admin "/admin/realms/demo/clients?clientId=demo-gateway" \
  '.[0].attributes["team.marker"] == "kept"' "demo-gateway lost its team.marker attribute"
expect_admin "/admin/realms/demo/clients?clientId=demo-gateway" \
  '.[0].attributes["pkce.code.challenge.method"] == "S256"' "demo-gateway has no PKCE S256"
expect_admin "/admin/realms/demo/clients?clientId=demo-gateway" \
  '.[0].attributes["post.logout.redirect.uris"] | contains("http://localhost:8080/")' \
  "demo-gateway has no post-logout redirect"
expect_admin "/admin/realms/demo/clients?clientId=demo-gateway" \
  '.[0] | (.attributes["backchannel.logout.url"] // "") == ""' "demo-gateway has a back-channel logout URL"
expect_admin "/admin/realms/demo/clients?clientId=demo-gateway" \
  '.[0] | (.publicClient == false and .directAccessGrantsEnabled == false)' \
  "demo-gateway is public or still allows direct grants"
pass team-gateway-client

# --- step: mobile-client ----------------------------------------------------------------------
expect_admin "/admin/realms/demo/clients?clientId=demo-mobile" \
  '.[0] | (.publicClient == true and .standardFlowEnabled == true
       and .attributes["pkce.code.challenge.method"] == "S256"
       and .directAccessGrantsEnabled == false and .implicitFlowEnabled == false
       and .redirectUris == ["com.example.demo:/oauth2redirect"])' \
  "demo-mobile is not a public PKCE client with the mobile redirect URI"
for client in demo-gateway demo-mobile; do
  uuid=$(admin_api GET "/admin/realms/demo/clients?clientId=$client" | jq -r '.[0].id')
  expect_admin "/admin/realms/demo/clients/$uuid/default-client-scopes" \
    'map(.name) | (index("demo-api-audience") != null and index("basic") != null and index("roles") != null)' \
    "$client lacks demo-api-audience, basic or roles as default scopes"
done
pass mobile-client

# --- step: audit-client -----------------------------------------------------------------------
expect_admin "/admin/realms/demo/clients?clientId=demo-audit" \
  '.[0] | (.publicClient == false and .standardFlowEnabled == true and .directAccessGrantsEnabled == false
       and .implicitFlowEnabled == false and .serviceAccountsEnabled == false
       and .attributes["pkce.code.challenge.method"] == "S256"
       and .redirectUris == ["http://localhost:18090/login/oauth2/code/keycloak"]
       and .attributes["post.logout.redirect.uris"] == "http://localhost:18090/" and (.webOrigins // []) == [])' \
  "demo-audit is not a confidential PKCE client with the console redirect URI"
expect_admin "/admin/realms/demo/clients?clientId=demo-audit" \
  'any(.[0].protocolMappers[]; .name == "realm roles in ID token" and .protocolMapper == "oidc-usermodel-realm-role-mapper"
     and .config["claim.name"] == "realm_access.roles" and .config["multivalued"] == "true"
     and .config["id.token.claim"] == "true" and .config["access.token.claim"] == "true"
     and .config["userinfo.token.claim"] == "true" and .config["jsonType.label"] == "String")' \
  "demo-audit has no realm roles mapper for the ID token"
expect_admin /admin/realms/demo/roles 'any(.[]; .name == "auditor")' "realm demo has no role auditor"
uuid=$(admin_api GET "/admin/realms/demo/clients?clientId=demo-audit" | jq -r '.[0].id')
expect_admin "/admin/realms/demo/clients/$uuid/default-client-scopes" \
  'map(.name) | (index("demo-api-audience") == null and index("basic") != null and index("roles") != null)' \
  "demo-audit has the audience scope, or lacks basic or roles"
pass audit-client

# --- step: realm-security ---------------------------------------------------------------------
expect_admin /admin/realms/demo \
  '(.accessTokenLifespan <= 300) and .revokeRefreshToken == true and .refreshTokenMaxReuse == 0
     and .bruteForceProtected == true and .failureFactor == 5 and .waitIncrementSeconds == 60
     and .maxFailureWaitSeconds == 900' \
  "realm demo does not hold the raised security settings"
pass realm-security

# --- steps: strict-1, strict-state, strict-2 ----------------------------------------------------
# A realm that is already stricter keeps its own values; only what is weaker is raised.
STRICT_VARS=(KC_REALM=demo-strict SYSTEM_AUDIENCE=strict-api GATEWAY_CLIENT_ID=strict-gateway MOBILE_CLIENT_ID=strict-mobile)
run_overlay strict-1 0 "${STRICT_VARS[@]}" --
expect_line strict-1 '^kept realm demo-strict: accessTokenLifespan 120 \(stricter than 300\)$'
expect_line strict-1 '^kept realm demo-strict: brute-force detection \(as the realm sets it: failureFactor 3, waitIncrementSeconds 120, maxFailureWaitSeconds 1800\)$'
expect_line strict-1 '^kept realm demo-strict: passwordPolicy length\(16\) \(the realm.s own\)$'
expect_line strict-1 '^changed realm demo-strict: revokeRefreshToken false -> true$'
pass strict-1

expect_admin /admin/realms/demo-strict \
  '.accessTokenLifespan == 120 and .failureFactor == 3 and .waitIncrementSeconds == 120
     and .maxFailureWaitSeconds == 1800 and .passwordPolicy == "length(16)"' \
  "realm demo-strict lost its own stricter settings"
pass strict-state

run_overlay strict-2 0 "${STRICT_VARS[@]}" --
expect_line strict-2 '^overlay: 0 changes$'
pass strict-2 "overlay: 0 changes"

# --- step: conformance-config ---------------------------------------------------------------
# The configuration level, read-only, against the realm the overlay has just set up.
CONFIG_CHECKS="discovery key-set roles-exist audience-scope audience-scope-default-gateway audience-scope-default-mobile realm-default-scopes gateway-client mobile-client token-lifespan refresh-rotation brute-force audit-role audit-client"
run_conformance conformance-config 0 --
for check in $CONFIG_CHECKS; do
  expect_line conformance-config "^ok   $check\$"
done
expect_line conformance-config '^conformance: 14 passed, 0 failed$'
pass conformance-config "14 checks"

# --- step: conformance-strict -----------------------------------------------------------------
# Configuration is allowed in prod.
run_conformance conformance-strict 0 KC_REALM=demo-strict SYSTEM_AUDIENCE=strict-api \
  GATEWAY_CLIENT_ID=strict-gateway MOBILE_CLIENT_ID=strict-mobile ENVIRONMENT=prod --
expect_line conformance-strict '^conformance: 14 passed, 0 failed$'
pass conformance-strict "demo-strict, prod"

# --- step: refuse-audit-half ------------------------------------------------------------------
# One of the two keys alone stops the overlay and the check before any call, naming both.
{ grep -v '^AUDIT_CONSOLE_BASE_URL=' "$KC_DIR/demo.env"; } > "$LOGS/audit-half.env"
run_overlay refuse-audit-half 2 -- --env "$LOGS/audit-half.env"
expect_line refuse-audit-half 'AUDIT_CONSOLE_CLIENT_ID and AUDIT_CONSOLE_BASE_URL go together'
run_conformance refuse-audit-half-conformance 2 -- --env "$LOGS/audit-half.env"
expect_line refuse-audit-half-conformance 'AUDIT_CONSOLE_CLIENT_ID and AUDIT_CONSOLE_BASE_URL go together'
pass refuse-audit-half

# --- step: conformance-detects ----------------------------------------------------------------
# A drifted realm fails the check; the overlay repairs it; the check passes again.
uuid=$(admin_api GET "/admin/realms/demo/clients?clientId=demo-mobile" | jq -r '.[0].id')
admin_api GET "/admin/realms/demo/clients/$uuid" | jq '.directAccessGrantsEnabled = true' > "$LOGS/mobile-drift.json" \
  || fail "conformance-detects: cannot read demo-mobile"
admin_do PUT "/admin/realms/demo/clients/$uuid" "$LOGS/mobile-drift.json"
run_conformance conformance-detects 1 --
expect_line conformance-detects '^FAIL mobile-client: '
run_overlay repair 0 --
expect_line repair '^changed client demo-mobile: directAccessGrantsEnabled true -> false$'
run_conformance conformance-repaired 0 --
expect_line conformance-repaired '^conformance: 14 passed, 0 failed$'
pass conformance-detects "mobile-client failed, repaired, passes"

# --- step: audit-mapper-drift ---------------------------------------------------------------------
# A mapper that left the ID token out is caught by the check, and the overlay puts it back.
uuid=$(admin_api GET "/admin/realms/demo/clients?clientId=demo-audit" | jq -r '.[0].id')
mapper=$(admin_api GET "/admin/realms/demo/clients/$uuid/protocol-mappers/models" \
  | jq -c 'first(.[] | select(.name == "realm roles in ID token")) | .config["id.token.claim"] = "false"')
printf '%s' "$mapper" > "$LOGS/audit-mapper-drift.json"
admin_do PUT "/admin/realms/demo/clients/$uuid/protocol-mappers/models/$(printf '%s' "$mapper" | jq -r .id)" "$LOGS/audit-mapper-drift.json"
run_conformance audit-drift 1 --
expect_line audit-drift '^FAIL audit-client: '
run_overlay audit-repair 0 --
expect_line audit-repair '^changed client demo-audit: mapper realm roles in ID token id.token.claim false -> true$'
run_conformance audit-repaired 0 --
# The audience scope added back to the console client is caught and taken off again.
aud_scope=$(admin_api GET /admin/realms/demo/client-scopes | jq -r 'first(.[] | select(.name == "demo-api-audience") | .id)')
admin_do PUT "/admin/realms/demo/clients/$uuid/default-client-scopes/$aud_scope"
run_conformance audit-aud-drift 1 --
expect_line audit-aud-drift '^FAIL audit-client: '
run_overlay audit-aud-repair 0 --
expect_line audit-aud-repair '^removed client demo-audit default scope demo-api-audience$'
run_conformance audit-aud-repaired 0 --
run_overlay audit-reserved-id 2 AUDIT_CONSOLE_CLIENT_ID=demo-gateway --
expect_line audit-reserved-id 'the console needs its own client'
run_overlay audit-space-id 2 "AUDIT_CONSOLE_CLIENT_ID=demo audit" --
expect_line audit-space-id 'must not contain white space'
expect_line audit-repaired '^conformance: 14 passed, 0 failed$'
pass audit-mapper-drift "id.token.claim false failed, repaired, passes"

# --- step: conformance-tokens -----------------------------------------------------------------
# The token level: the test user signs in through demo-api-conformance, the gateway client
# introspects, and the user's sessions are ended. No secret, password or token reaches the log.
TOKEN_CHECKS="token-sub token-aud token-roles token-lifetime introspection-active introspection-claims introspection-after-logout"
run_conformance conformance-tokens 0 -- --tokens
for check in $CONFIG_CHECKS $TOKEN_CHECKS; do
  expect_line conformance-tokens "^ok   $check\$"
done
expect_line conformance-tokens '^conformance: 21 passed, 0 failed$'
expect_no_line conformance-tokens "$TEST_PW"
expect_no_line conformance-tokens 'eyJ'
pass conformance-tokens "21 checks"

# --- step: refuse-prod-tokens -----------------------------------------------------------------
# The refusal comes before any call: the unreachable KC_URL is never tried.
run_conformance refuse-prod-tokens 2 ENVIRONMENT=prod KC_URL=http://127.0.0.1:9 -- --tokens
expect_line refuse-prod-tokens 'refused when ENVIRONMENT=prod'
expect_no_line refuse-prod-tokens '^(ok   |FAIL discovery)'
pass refuse-prod-tokens

# --- step: refuse-prod-env-override ------------------------------------------------------------
# A file that says prod is not lifted by an exported ENVIRONMENT=dev, and a file and environment
# that disagree are refused too; both before any call (the unreachable KC_URL is never tried).
sed 's/^ENVIRONMENT=.*/ENVIRONMENT=prod/' "$KC_DIR/demo.env" > "$LOGS/prod.env"
sed 's/^ENVIRONMENT=.*/ENVIRONMENT=staging/' "$KC_DIR/demo.env" > "$LOGS/staging.env"
UNREACHABLE=(ENVIRONMENT=dev KC_URL=http://127.0.0.1:9 KC_DOCKER_NETWORK=)
run_overlay refuse-prod-env-override 2 "${UNREACHABLE[@]}" -- --env "$LOGS/prod.env" --test-client
expect_line refuse-prod-env-override '^note: ENVIRONMENT from the environment overrides '
expect_line refuse-prod-env-override '^FAIL overlay: --test-client is refused when ENVIRONMENT=prod$'
expect_no_line refuse-prod-env-override 'cannot sign in'
run_conformance refuse-prod-env-override 2 "${UNREACHABLE[@]}" -- --env "$LOGS/prod.env" --tokens
expect_line refuse-prod-env-override '^FAIL conformance: the token level is refused when ENVIRONMENT=prod$'
expect_no_line refuse-prod-env-override '^(ok   |FAIL discovery)|cannot sign in'
run_overlay refuse-env-mismatch 2 "${UNREACHABLE[@]}" -- --env "$LOGS/staging.env" --test-client
expect_line refuse-env-mismatch "^FAIL overlay: --test-client is refused: ENVIRONMENT is 'dev' in the environment but 'staging' in "
expect_no_line refuse-env-mismatch 'cannot sign in'
run_conformance refuse-env-mismatch 2 "${UNREACHABLE[@]}" -- --env "$LOGS/staging.env" --tokens
expect_line refuse-env-mismatch "^FAIL conformance: the token level is refused: ENVIRONMENT is 'dev' in the environment but 'staging' in "
expect_no_line refuse-env-mismatch '^(ok   |FAIL discovery)|cannot sign in'
pass refuse-prod-env-override "prod file with ENVIRONMENT=dev exported, and staging file with dev, refused"

# --- steps: firebase-good, firebase-bad -------------------------------------------------------
# A hand-made token: the payload is checked, the signature is not (the gateway's adapter
# verifies it). Discovery needs the internet, so firebase-good does not assert the exit code.
b64url() { jq -nc "$1" | base64 | tr '+/' '-_' | tr -d '=\n'; }
FB_HEAD=$(b64url '{"alg": "RS256"}')
FB_GOOD="$FB_HEAD.$(b64url '{"iss": "https://securetoken.google.com/demo-project", "aud": "demo-project", "sub": "u1", "roles": ["doctor"]}').x"
FB_BAD="$FB_HEAD.$(b64url '{"iss": "https://securetoken.google.com/demo-project", "aud": "other"}').x"
# firebase-good reads the token from stdin (the documented form); firebase-bad from the command line.
run_conformance firebase-good any -- --firebase demo-project --token - <<<"$FB_GOOD"
for check in firebase-iss firebase-aud firebase-sub firebase-roles; do
  expect_line firebase-good "^ok   $check\$"
done
expect_line firebase-good 'signature is not checked'
pass firebase-good
run_conformance firebase-bad 1 -- --firebase demo-project --token "$FB_BAD"
expect_line firebase-bad '^ok   firebase-iss$'
for check in firebase-aud firebase-sub firebase-roles; do
  expect_line firebase-bad "^FAIL $check: "
done
pass firebase-bad

# --- step: remove-test-client -----------------------------------------------------------------
# The test client and user go; a plain run afterwards has nothing to do.
run_overlay remove-test-client 0 -- --remove-test-client
expect_line remove-test-client '^removed client demo-api-conformance$'
expect_line remove-test-client '^removed user conformance-user$'
expect_admin "/admin/realms/demo/clients?clientId=demo-api-conformance" 'length == 0' \
  "demo-api-conformance still exists"
expect_admin "/admin/realms/demo/users?username=conformance-user&exact=true" 'length == 0' \
  "conformance-user still exists"
run_overlay run-3 0 --
expect_line run-3 '^overlay: 0 changes$'
pass remove-test-client "run-3: overlay: 0 changes"

# =====================================================================================
# Tenancy (P51): a realm per tenant, organizations in a shared realm, API clients.
# =====================================================================================
TENANT_ENV=$REPO/tests/keycloak/tenant.env
# The tenant-realm steps use demo.env without the User Profile attribute that only realm demo
# requires; the tenancy variables come from the environment.
grep -v '^TEST_USER_ATTRIBUTES=' "$KC_DIR/demo.env" > "$LOGS/tenant-realm.env"
ONE_ORIGIN=http://acme.localhost:8080
TWO_ORIGINS=http://acme.localhost:8080,https://care.example.org
tenant_vars() { # SLUG ORIGINS
  printf 'TENANCY=tenant-realm TENANT_ID=%s KC_REALM=t-%s KC_ADMIN_REALM=master GATEWAY_ORIGINS=%s' "$1" "$1" "$2"
}

# client_secret_of REALM CLIENT_ID: prints the client's secret (never logged; callers keep it in a
# variable and hand it to curl on stdin).
client_secret_of() {
  local id
  id=$(admin_api GET "/admin/realms/$1/clients?clientId=$2" | jq -r '.[0].id // empty')
  [ -n "$id" ] || fail "client $2 is missing in realm $1"
  admin_api GET "/admin/realms/$1/clients/$id/client-secret" | jq -r '.value // empty'
}

# token_claims REALM CLIENT_ID SECRET FORM_FIELD...: a token request; prints the decoded access token
# payload ("{}" when none). The secret and the fields go to curl on stdin.
token_claims() {
  local realm=$1 cid=$2 secret=$3 answer tok
  shift 3
  answer=$({
    printf 'url = "http://127.0.0.1:%s/realms/%s/protocol/openid-connect/token"\n' "$PORT" "$realm"
    printf 'data-urlencode = "client_id=%s"\ndata-urlencode = "client_secret=%s"\n' "$cid" "$secret"
    local f
    for f in "$@"; do printf 'data-urlencode = "%s"\n' "$f"; done
  } | curl -sS -K - 2>>"$LOGS/admin-api.log")
  tok=$(printf '%s' "$answer" | jq -r '.access_token // empty')
  [ -n "$tok" ] || { echo '{}'; return 0; }
  printf '%s' "$tok" | jq -R 'split(".")[1] | gsub("-"; "+") | gsub("_"; "/") | . + ("=" * ((4 - length % 4) % 4)) | @base64d | fromjson'
}


# --- step: tenant-realm-create ----------------------------------------------------------------
run_overlay tenant-realm-create 0 $(tenant_vars acme "$ONE_ORIGIN") -- --env "$LOGS/tenant-realm.env" --create-realm --test-client
expect_line tenant-realm-create '^created realm t-acme$'
expect_line tenant-realm-create '^created client-scope demo-api-tenant$'
expect_line tenant-realm-create '^created client demo-gateway$'
pass tenant-realm-create "$(grep -E '^overlay: ' "$LOGS/tenant-realm-create.log")"

# --- step: tenant-realm-again -----------------------------------------------------------------
run_overlay tenant-realm-again 0 $(tenant_vars acme "$ONE_ORIGIN") -- --env "$LOGS/tenant-realm.env" --create-realm --test-client
expect_line tenant-realm-again '^overlay: 0 changes$'
expect_no_line tenant-realm-again '^created realm'
pass tenant-realm-again "overlay: 0 changes"

# --- step: tenant-realm-redirects -------------------------------------------------------------
run_overlay tenant-realm-redirects 0 $(tenant_vars acme "$TWO_ORIGINS") -- --env "$LOGS/tenant-realm.env" --create-realm --test-client
expect_line tenant-realm-redirects '^added client demo-gateway: redirectUris https://care.example.org/login/oauth2/code/tenant-acme$'
expect_admin "/admin/realms/t-acme/clients?clientId=demo-gateway" \
  '.[0] | (.redirectUris | (index("http://acme.localhost:8080/login/oauth2/code/tenant-acme") != null
       and index("https://care.example.org/login/oauth2/code/tenant-acme") != null))' \
  "t-acme demo-gateway lacks a tenant redirect URI"
expect_admin "/admin/realms/t-acme/clients?clientId=demo-gateway" \
  '.[0].attributes["post.logout.redirect.uris"] | (contains("http://acme.localhost:8080/") and contains("https://care.example.org/"))' \
  "t-acme demo-gateway lacks a post-logout URI"
expect_admin "/admin/realms/t-acme/clients?clientId=demo-gateway" \
  '.[0].webOrigins | (index("http://acme.localhost:8080") != null and index("https://care.example.org") != null)' \
  "t-acme demo-gateway lacks a web origin"
run_overlay tenant-realm-redirects-again 0 $(tenant_vars acme "$TWO_ORIGINS") -- --env "$LOGS/tenant-realm.env" --create-realm --test-client
expect_line tenant-realm-redirects-again '^overlay: 0 changes$'
# Origins are only ever added: a run with one origin keeps both.
run_overlay tenant-realm-redirects-one 0 $(tenant_vars acme "$ONE_ORIGIN") -- --env "$LOGS/tenant-realm.env" --create-realm --test-client
expect_line tenant-realm-redirects-one '^overlay: 0 changes$'
expect_admin "/admin/realms/t-acme/clients?clientId=demo-gateway" \
  '.[0].redirectUris | index("https://care.example.org/login/oauth2/code/tenant-acme") != null' \
  "t-acme demo-gateway lost a redirect URI"
pass tenant-realm-redirects

# --- step: refuse-realm-name ------------------------------------------------------------------
run_overlay refuse-realm-name 2 TENANCY=tenant-realm TENANT_ID=acme KC_REALM=acme GATEWAY_ORIGINS="$ONE_ORIGIN" -- --env "$LOGS/tenant-realm.env"
expect_line refuse-realm-name 'KC_REALM must be t-acme'
expect_no_line refuse-realm-name 'cannot sign in'
pass refuse-realm-name

# --- step: refuse-create-realm-without-tenancy --------------------------------------------------
run_overlay refuse-create-realm-without-tenancy 2 -- --create-realm
expect_line refuse-create-realm-without-tenancy '^FAIL overlay: --create-realm needs TENANCY=tenant-realm$'
pass refuse-create-realm-without-tenancy

# --- step: refuse-tenancy-inputs ----------------------------------------------------------------
run_overlay refuse-tenancy-value 2 TENANCY=both --
expect_line refuse-tenancy-value 'TENANCY must be'
run_overlay refuse-tenant-id 2 TENANCY=tenant-realm TENANT_ID=Acme KC_REALM=t-Acme GATEWAY_ORIGINS="$ONE_ORIGIN" --
expect_line refuse-tenant-id 'TENANT_ID'
run_overlay refuse-origin 2 $(tenant_vars acme "http://acme.localhost:8080/path") -- --env "$LOGS/tenant-realm.env"
expect_line refuse-origin 'GATEWAY_ORIGINS'
run_overlay refuse-api-client-roles 2 $(tenant_vars acme "$ONE_ORIGIN") -- --env "$LOGS/tenant-realm.env" --api-client acme
expect_line refuse-api-client-roles 'API_CLIENT_ROLES'
run_overlay refuse-api-client-role-unknown 2 $(tenant_vars acme "$ONE_ORIGIN") API_CLIENT_ROLES=surgeon -- --env "$LOGS/tenant-realm.env" --api-client acme
expect_line refuse-api-client-role-unknown 'surgeon'
run_overlay refuse-api-client-slug 2 $(tenant_vars acme "$ONE_ORIGIN") API_CLIENT_ROLES=doctor -- --env "$LOGS/tenant-realm.env" --api-client beta
expect_line refuse-api-client-slug 'must equal TENANT_ID'
run_overlay refuse-api-client-jwks 2 $(tenant_vars acme "$ONE_ORIGIN") API_CLIENT_ROLES=doctor API_CLIENT_AUTH=private-key-jwt API_CLIENT_JWKS_URL=http://x.example/jwks -- --env "$LOGS/tenant-realm.env" --api-client acme
expect_line refuse-api-client-jwks 'API_CLIENT_JWKS_URL'
pass refuse-tenancy-inputs

# --- step: tenant-realm-token -------------------------------------------------------------------
TR_CONF=(TENANCY=tenant-realm TENANT_ID=acme KC_REALM=t-acme KC_ADMIN_REALM=master)
run_conformance tenant-realm-token 0 "${TR_CONF[@]}" -- --env "$LOGS/tenant-realm.env" --tokens
for check in tenant-scope tenant-mode-clients token-tenant-id token-tenant-mode; do
  expect_line tenant-realm-token "^ok   $check\$"
done
expect_line tenant-realm-token '^conformance: 25 passed, 0 failed$'
expect_no_line tenant-realm-token "$TEST_PW"
expect_no_line tenant-realm-token 'eyJ'
TEST_SECRET_ACME=$(client_secret_of t-acme demo-api-conformance)
claims=$(token_claims t-acme demo-api-conformance "$TEST_SECRET_ACME" grant_type=password scope=openid username=conformance-user "password=$TEST_PW")
printf '%s' "$claims" | jq '{tenant_id, tenant_mode}' > "$LOGS/tenant-realm-claims.json"
printf '%s' "$claims" | jq -e '.tenant_id == "acme" and .tenant_mode == "realm"' >/dev/null \
  || fail "tenant-realm-token: the claims are not tenant_id=acme, tenant_mode=realm (see $LOGS/tenant-realm-claims.json)"
pass tenant-realm-token "tenant_id=acme tenant_mode=realm, 25 checks"

# --- step: tenant-realm-audit-redirect ----------------------------------------------------------
# The audit console signs a tenant's auditors in through its registration tenant-<slug>, so the console's client in a
# tenant realm has that redirect URI. A realm made before the overlay set it (only .../code/keycloak) fails
# audit-client, and a re-run of the overlay adds the URI.
expect_admin "/admin/realms/t-acme/clients?clientId=demo-audit" \
  '.[0].redirectUris == ["http://localhost:18090/login/oauth2/code/tenant-acme"]' \
  "t-acme demo-audit does not have exactly the tenant redirect URI"
uuid=$(admin_api GET "/admin/realms/t-acme/clients?clientId=demo-audit" | jq -r '.[0].id')
admin_api GET "/admin/realms/t-acme/clients/$uuid" \
  | jq 'del(.secret) | .redirectUris = ["http://localhost:18090/login/oauth2/code/keycloak"]' > "$LOGS/audit-redirect-old.json" \
  || fail "tenant-realm-audit-redirect: cannot read t-acme demo-audit"
admin_do PUT "/admin/realms/t-acme/clients/$uuid" "$LOGS/audit-redirect-old.json"
run_conformance tenant-realm-audit-old 1 "${TR_CONF[@]}" -- --env "$LOGS/tenant-realm.env"
expect_line tenant-realm-audit-old '^FAIL audit-client: demo-audit lacks the redirect URI http://localhost:18090/login/oauth2/code/tenant-acme '
run_overlay tenant-realm-audit-repair 0 $(tenant_vars acme "$ONE_ORIGIN") -- --env "$LOGS/tenant-realm.env" --create-realm --test-client
expect_line tenant-realm-audit-repair '^added client demo-audit: redirectUris http://localhost:18090/login/oauth2/code/tenant-acme$'
run_conformance tenant-realm-audit-repaired 0 "${TR_CONF[@]}" -- --env "$LOGS/tenant-realm.env"
expect_line tenant-realm-audit-repaired '^ok   audit-client$'
pass tenant-realm-audit-redirect "the tenant redirect URI, missing in an old realm: audit-client failed, re-run added it"

# --- step: tenant-realm-api-client --------------------------------------------------------------
API_VARS=(API_CLIENT_ROLES=doctor)
run_overlay tenant-realm-api-client 0 $(tenant_vars acme "$ONE_ORIGIN") "${API_VARS[@]}" -- --env "$LOGS/tenant-realm.env" --api-client acme
expect_line tenant-realm-api-client '^created client api-acme$'
expect_line tenant-realm-api-client '^added user service-account-api-acme: realm role doctor$'
expect_line tenant-realm-api-client '^secret: .*api-acme'
expect_no_line tenant-realm-api-client 'eyJ'
run_overlay tenant-realm-api-client-again 0 $(tenant_vars acme "$ONE_ORIGIN") "${API_VARS[@]}" -- --env "$LOGS/tenant-realm.env" --api-client acme
expect_line tenant-realm-api-client-again '^overlay: 0 changes$'
API_SECRET=$(client_secret_of t-acme api-acme)
claims=$(token_claims t-acme api-acme "$API_SECRET" grant_type=client_credentials)
printf '%s' "$claims" | jq '{tenant_id, tenant_mode, aud, roles: .realm_access.roles}' > "$LOGS/tenant-realm-api-claims.json"
printf '%s' "$claims" | jq -e '.tenant_id == "acme" and .tenant_mode == "api-client"
  and (.realm_access.roles | index("doctor") != null)
  and (.aud | (if type == "array" then . else [.] end) | index("demo-api") != null)' >/dev/null \
  || fail "tenant-realm-api-client: the api-acme token claims are wrong (see $LOGS/tenant-realm-api-claims.json)"
expect_admin "/admin/realms/t-acme/clients?clientId=api-acme" \
  '.[0] | (.publicClient == false and .serviceAccountsEnabled == true and .standardFlowEnabled == false
       and .directAccessGrantsEnabled == false and .implicitFlowEnabled == false)' \
  "api-acme is not a confidential service-account client without flows"
run_conformance tenant-realm-api-conformance 0 "${TR_CONF[@]}" "${API_VARS[@]}" -- --env "$LOGS/tenant-realm.env" --tokens --api-client acme
expect_line tenant-realm-api-conformance '^ok   api-client$'
expect_line tenant-realm-api-conformance '^ok   client-token-tenant$'
expect_no_line tenant-realm-api-conformance "$API_SECRET"
pass tenant-realm-api-client "tenant_id=acme tenant_mode=api-client, role doctor"

# --- step: tenant-realm-private-key-jwt ---------------------------------------------------------
run_overlay tenant-realm-jwt 0 $(tenant_vars acme "$ONE_ORIGIN") "${API_VARS[@]}" API_CLIENT_AUTH=private-key-jwt \
  API_CLIENT_JWKS_URL=https://jwks.example.org/acme.json -- --env "$LOGS/tenant-realm.env" --api-client acme
expect_line tenant-realm-jwt 'clientAuthenticatorType client-secret -> client-jwt'
expect_admin "/admin/realms/t-acme/clients?clientId=api-acme" \
  '.[0] | (.clientAuthenticatorType == "client-jwt" and .attributes["use.jwks.url"] == "true"
       and .attributes["jwks.url"] == "https://jwks.example.org/acme.json")' \
  "api-acme is not a private-key-jwt client with the JWKS URL"
pass tenant-realm-private-key-jwt

# --- step: shared-realm -------------------------------------------------------------------------
run_overlay shared-realm 0 -- --env "$TENANT_ENV" --test-client
expect_line shared-realm '^created client demo-registry$'
expect_line shared-realm '^created role platform-admin$'
expect_line shared-realm '^created role platform-auditor$'
expect_admin /admin/realms/demo '.organizationsEnabled == true' "realm demo has no organizations"
expect_admin /admin/realms/demo/client-scopes \
  'any(.[] | select(.name == "organization") | .protocolMappers[];
       .name == "tenant_id" and .protocolMapper == "oidc-organization-membership-mapper"
       and .config["claim.name"] == "tenant_id" and .config["multivalued"] == "false"
       and .config["access.token.claim"] == "true" and .config["id.token.claim"] == "true"
       and .config["introspection.token.claim"] == "true")' \
  "the organization scope has no tenant_id membership mapper"
expect_admin /admin/realms/demo/client-scopes \
  'any(.[] | select(.name == "organization") | .protocolMappers[];
       .name == "tenant_mode" and .protocolMapper == "oidc-hardcoded-claim-mapper"
       and .config["claim.value"] == "organization" and .config["introspection.token.claim"] == "true")' \
  "the organization scope has no tenant_mode mapper"
expect_admin /admin/realms/demo/client-scopes \
  'any(.[] | select(.name == "organization") | .protocolMappers[];
       .name == "organization" and .protocolMapper == "oidc-organization-membership-mapper"
       and .config["claim.name"] == "organization" and .config["multivalued"] == "true"
       and .config["addOrganizationId"] == "true" and .config["introspection.token.claim"] == "true")' \
  "the organization scope has no organization membership mapper with the id"
expect_admin /admin/realms/demo/roles 'map(.name) | (index("platform-admin") != null and index("platform-auditor") != null)' \
  "realm demo lacks platform-admin or platform-auditor"
expect_admin "/admin/realms/demo/clients?clientId=demo-registry" \
  '.[0] | (.publicClient == false and .standardFlowEnabled == true and .directAccessGrantsEnabled == false)' \
  "demo-registry is not a confidential standard-flow client"
expect_admin "/admin/realms/demo/clients?clientId=demo-registry" \
  '.[0].attributes["post.logout.redirect.uris"] | (split("##") | (index("http://localhost:18100/tenants") != null))' \
  "demo-registry does not allow the post-logout redirect to /tenants"
expect_admin "/admin/realms/demo/clients?clientId=demo-registry" \
  '.[0].protocolMappers | any(.[]; .name == "realm roles in ID token" and .config["claim.name"] == "realm_access.roles" and .config["id.token.claim"] == "true")' \
  "demo-registry has no realm roles in its ID token"
uuid=$(admin_api GET "/admin/realms/demo/clients?clientId=demo-registry" | jq -r '.[0].id')
expect_admin "/admin/realms/demo/clients/$uuid/default-client-scopes" \
  'map(.name) | (index("demo-api-audience") != null and index("basic") != null and index("roles") != null)' \
  "demo-registry lacks the audience scope: a platform-admin token would carry no aud"
for client in demo-gateway demo-mobile; do
  uuid=$(admin_api GET "/admin/realms/demo/clients?clientId=$client" | jq -r '.[0].id')
  expect_admin "/admin/realms/demo/clients/$uuid/optional-client-scopes" 'any(.[]; .name == "organization")' \
    "$client has no optional client scope organization"
done
run_overlay shared-realm-again 0 -- --env "$TENANT_ENV" --test-client
expect_line shared-realm-again '^overlay: 0 changes$'
run_conformance shared-realm-conformance 0 -- --env "$TENANT_ENV"
for check in organizations-enabled organization-tenant-mapper registry-role registry-client; do
  expect_line shared-realm-conformance "^ok   $check\$"
done
expect_line shared-realm-conformance '^conformance: 18 passed, 0 failed$'
pass shared-realm "organizations on, organization scope with three mappers, platform roles, registry console"

# --- step: conformance-registry-drift (R3-N-47) -------------------------------------------------------
# What the overlay sets, the check reads: direct grants on the registry console's client, the gateway client without PKCE,
# and a client-level access token lifespan of an hour each fail the check. The overlay repairs the first two; the lifespan
# attribute (which the overlay leaves alone) is taken off by hand; the check passes again. The client representations
# are written without their secret.
REG_UUID=$(admin_api GET "/admin/realms/demo/clients?clientId=demo-registry" | jq -r '.[0].id')
admin_api GET "/admin/realms/demo/clients/$REG_UUID" | jq 'del(.secret) | .directAccessGrantsEnabled = true' \
  > "$LOGS/registry-drift.json" || fail "conformance-registry-drift: cannot read demo-registry"
admin_do PUT "/admin/realms/demo/clients/$REG_UUID" "$LOGS/registry-drift.json"
GW_UUID_H=$(admin_api GET "/admin/realms/demo/clients?clientId=demo-gateway" | jq -r '.[0].id')
admin_api GET "/admin/realms/demo/clients/$GW_UUID_H" \
  | jq 'del(.secret) | .attributes["pkce.code.challenge.method"] = "" | .attributes["access.token.lifespan"] = "3600"' \
  > "$LOGS/gateway-drift.json" || fail "conformance-registry-drift: cannot read demo-gateway"
admin_do PUT "/admin/realms/demo/clients/$GW_UUID_H" "$LOGS/gateway-drift.json"
run_conformance conformance-registry-drift 1 -- --env "$TENANT_ENV"
for check in registry-client gateway-client token-lifespan; do
  expect_line conformance-registry-drift "^FAIL $check: "
done
expect_line conformance-registry-drift '^FAIL token-lifespan: .* demo-gateway'
expect_line conformance-registry-drift '^conformance: 15 passed, 3 failed$'
run_overlay registry-drift-repair 0 -- --env "$TENANT_ENV" --test-client
expect_line registry-drift-repair '^changed client demo-registry: directAccessGrantsEnabled true -> false$'
admin_api GET "/admin/realms/demo/clients/$GW_UUID_H" | jq 'del(.secret) | .attributes["access.token.lifespan"] = ""' \
  > "$LOGS/gateway-lifespan.json" || fail "conformance-registry-drift: cannot read demo-gateway"
admin_do PUT "/admin/realms/demo/clients/$GW_UUID_H" "$LOGS/gateway-lifespan.json"
run_conformance conformance-registry-repaired 0 -- --env "$TENANT_ENV"
expect_line conformance-registry-repaired '^conformance: 18 passed, 0 failed$'
pass conformance-registry-drift "registry-client, gateway-client (PKCE) and token-lifespan (client level) failed, repaired, pass"

# --- step: shared-realm-audit-scope --------------------------------------------------------------
# The audit console's client has organization as an optional scope too: an organization tenant's auditor signs in
# on the platform console with "openid organization" (P51 T§5.7). Keycloak gives a new client the built-in scope as
# optional already, so the harness takes it away first: the overlay adds it back and says so, as for the gateway.
AUDIT_UUID_H=$(admin_api GET "/admin/realms/demo/clients?clientId=demo-audit" | jq -r '.[0].id')
ORG_SCOPE_ID=$(admin_api GET /admin/realms/demo/client-scopes | jq -r 'first(.[] | select(.name == "organization") | .id)')
admin_do DELETE "/admin/realms/demo/clients/$AUDIT_UUID_H/optional-client-scopes/$ORG_SCOPE_ID"
expect_admin "/admin/realms/demo/clients/$AUDIT_UUID_H/optional-client-scopes" 'all(.[]; .name != "organization")' \
  "demo-audit still has the optional client scope organization after it was removed"
run_overlay shared-realm-audit-scope 0 -- --env "$TENANT_ENV" --test-client
expect_line shared-realm-audit-scope '^added client demo-audit: optional scope organization$'
expect_admin "/admin/realms/demo/clients/$AUDIT_UUID_H/optional-client-scopes" 'any(.[]; .name == "organization")' \
  "demo-audit has no optional client scope organization"
run_overlay shared-realm-audit-scope-again 0 -- --env "$TENANT_ENV" --test-client
expect_line shared-realm-audit-scope-again '^overlay: 0 changes$'
pass shared-realm-audit-scope "organization is an optional scope of the audit console client (added back, reported)"

# --- step: shared-realm-organization-token ---------------------------------------------------------
user=$(admin_api GET "/admin/realms/demo/users?username=conformance-user&exact=true" | jq -r '.[0].id')
for alias in acme beta; do
  jq -cn --arg a "$alias" '{name: $a, alias: $a, domains: [{name: ($a + ".tenants.internal"), verified: false}]}' > "$LOGS/org-$alias.json"
  admin_do POST /admin/realms/demo/organizations "$LOGS/org-$alias.json"
  org=$(admin_api GET "/admin/realms/demo/organizations?search=$alias&exact=true" | jq -r --arg a "$alias" 'first(.[] | select(.alias == $a) | .id)')
  [ -n "$org" ] && [ "$org" != null ] || fail "shared-realm-organization-token: organization $alias was not created"
  printf '"%s"' "$user" > "$LOGS/org-member.json"
  admin_do POST "/admin/realms/demo/organizations/$org/members" "$LOGS/org-member.json"
  eval "ORG_ID_$alias=$org"
done
TEST_SECRET_DEMO=$(client_secret_of demo demo-api-conformance)
GW_SECRET_DEMO=$(client_secret_of demo demo-gateway)
# introspect_org TOKEN_CLAIMS_FIELDS...: signs in with the scope, introspects with the gateway client.
org_token_and_introspection() { # SCOPE -> sets ORG_CLAIMS and ORG_INTRO
  local answer tok
  answer=$({
    printf 'url = "http://127.0.0.1:%s/realms/demo/protocol/openid-connect/token"\n' "$PORT"
    printf 'data-urlencode = "client_id=demo-api-conformance"\ndata-urlencode = "client_secret=%s"\n' "$TEST_SECRET_DEMO"
    printf 'data-urlencode = "grant_type=password"\ndata-urlencode = "scope=%s"\n' "$1"
    printf 'data-urlencode = "username=conformance-user"\ndata-urlencode = "password=%s"\n' "$TEST_PW"
  } | curl -sS -K -)
  tok=$(printf '%s' "$answer" | jq -r '.access_token // empty')
  [ -n "$tok" ] || fail "shared-realm-organization-token: no token for scope '$1' ($(printf '%s' "$answer" | jq -r '.error_description // .error // "no answer"'))"
  ORG_CLAIMS=$(printf '%s' "$tok" | jq -R 'split(".")[1] | gsub("-"; "+") | gsub("_"; "/") | . + ("=" * ((4 - length % 4) % 4)) | @base64d | fromjson')
  ORG_INTRO=$({
    printf 'url = "http://127.0.0.1:%s/realms/demo/protocol/openid-connect/token/introspect"\n' "$PORT"
    printf 'data-urlencode = "client_id=demo-gateway"\ndata-urlencode = "client_secret=%s"\n' "$GW_SECRET_DEMO"
    printf 'data-urlencode = "token=%s"\n' "$tok"
  } | curl -sS -K -)
}
org_token_and_introspection "openid organization:acme"
for kind in claims intro; do
  if [ "$kind" = claims ]; then body=$ORG_CLAIMS; else body=$ORG_INTRO; fi
  printf '%s' "$body" | jq '{active, tenant_id, tenant_mode, organization}' > "$LOGS/shared-realm-$kind.json"
  printf '%s' "$body" | jq -e --arg id "$ORG_ID_acme" '.tenant_id == "acme" and .tenant_mode == "organization"
      and .organization == {"acme": {"id": $id}}' >/dev/null \
    || fail "shared-realm-organization-token: the $kind claims are not tenant_id \"acme\", tenant_mode organization, organization {acme: {id}} (see $LOGS/shared-realm-$kind.json)"
done
printf '%s' "$ORG_INTRO" | jq -e '.active == true' >/dev/null || fail "shared-realm-organization-token: the introspection answer is not active"
org_token_and_introspection "openid"
for kind in claims intro; do
  if [ "$kind" = claims ]; then body=$ORG_CLAIMS; else body=$ORG_INTRO; fi
  printf '%s' "$body" | jq -e 'has("tenant_id") | not' >/dev/null || fail "shared-realm-organization-token: the $kind without an organization scope has tenant_id"
  printf '%s' "$body" | jq -e 'has("organization") | not' >/dev/null || fail "shared-realm-organization-token: the $kind without an organization scope has organization"
  printf '%s' "$body" | jq -e 'has("tenant_mode") | not' >/dev/null || fail "shared-realm-organization-token: the $kind without an organization scope has tenant_mode"
done
pass shared-realm-organization-token "tenant_id \"acme\", tenant_mode organization, organization {acme: {id}}, token and introspection"

# --- step: shared-realm-api-client --------------------------------------------------------------
run_overlay shared-realm-api-client 0 API_CLIENT_ROLES=doctor -- --env "$TENANT_ENV" --test-client --api-client beta
expect_line shared-realm-api-client '^created client api-beta$'
BETA_SECRET=$(client_secret_of demo api-beta)
claims=$(token_claims demo api-beta "$BETA_SECRET" grant_type=client_credentials)
printf '%s' "$claims" | jq -e '.tenant_id == "beta" and .tenant_mode == "api-client"' >/dev/null \
  || fail "shared-realm-api-client: the api-beta token has no tenant_id=beta, tenant_mode=api-client"
run_overlay shared-realm-api-client-again 0 API_CLIENT_ROLES=doctor -- --env "$TENANT_ENV" --test-client --api-client beta
expect_line shared-realm-api-client-again '^overlay: 0 changes$'
pass shared-realm-api-client "tenant_id=beta tenant_mode=api-client"

# --- step: conformance-each-tenant-realm ------------------------------------------------------------
run_overlay tenant-realm-beta 0 $(tenant_vars beta "http://beta.localhost:8080") -- --env "$LOGS/tenant-realm.env" --create-realm
expect_line tenant-realm-beta '^created realm t-beta$'
run_conformance conformance-each-tenant-realm 0 KC_ADMIN_REALM=master -- --env "$LOGS/tenant-realm.env" --each-tenant-realm
expect_line conformance-each-tenant-realm '^realm t-acme: [0-9]+ passed, 0 failed$'
expect_line conformance-each-tenant-realm '^realm t-beta: [0-9]+ passed, 0 failed$'
expect_line conformance-each-tenant-realm '^conformance: [0-9]+ passed, 0 failed$'
# A drifted tenant realm is named and fails the run.
uuid=$(admin_api GET "/admin/realms/t-beta/clients?clientId=demo-gateway" | jq -r '.[0].id')
mapper=$(admin_api GET "/admin/realms/t-beta/clients/$uuid/protocol-mappers/models" | jq -c 'first(.[] | select(.name == "tenant_mode"))')
admin_do DELETE "/admin/realms/t-beta/clients/$uuid/protocol-mappers/models/$(printf '%s' "$mapper" | jq -r .id)"
run_conformance conformance-each-tenant-realm-drift 1 KC_ADMIN_REALM=master -- --env "$LOGS/tenant-realm.env" --each-tenant-realm
expect_line conformance-each-tenant-realm-drift '^realm t-acme: [0-9]+ passed, 0 failed$'
expect_line conformance-each-tenant-realm-drift '^realm t-beta: [0-9]+ passed, [1-9][0-9]* failed$'
pass conformance-each-tenant-realm "t-acme and t-beta, drift in t-beta found"

# --- step: untenanted-unchanged -------------------------------------------------------------------
# The original demo overlay, without TENANCY, after the shared-realm run: nothing to do, and nothing
# the shared realm added was removed.
run_overlay untenanted-unchanged 0 -- --test-client
expect_line untenanted-unchanged '^overlay: 0 changes$'
expect_admin /admin/realms/demo '.organizationsEnabled == true' "the untenanted run lowered organizationsEnabled"
expect_admin /admin/realms/demo/client-scopes 'any(.[]; .name == "organization")' "the organization scope is gone"
run_conformance untenanted-unchanged-conformance 0 --
expect_line untenanted-unchanged-conformance '^conformance: 14 passed, 0 failed$'
pass untenanted-unchanged "overlay: 0 changes"


pass overlay "all steps"
