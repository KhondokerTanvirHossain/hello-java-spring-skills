# shellcheck shell=bash
# The tenancy smokes' registry helper (P51): the only copies of the tenant registry's call paths
# (platform/tenant-registry/README.md, "The API"), and the user token of a demo tenant. The smoke of the demos' tenancy
# overlay (tests/tenancy/up.sh) and the analytics smoke source it.
#
# Source it after tests/lib/demo-auth.sh and after defining compose() (the smoke's docker compose, with its project and
# both compose files: demo_token_init reads each realm's conformance client secret with kcadm.sh inside the keycloak
# container), then:
#   registry_token              prints a platform-admin token: platform-admin1 (keycloak/seed.sh, SEED_EXTRA_USERS) of the
#                               shared realm demo, through its conformance client, so aud holds demo-api, the registry's
#                               REGISTRY_JWT_AUDIENCE
#   registry_get SLUG           the tenant's whole answer (GET /api/tenants/{id}) on stdout; non-zero unless 200
#   registry_status SLUG        prints the tenant's data.status (provisioning, active, suspended, offboarding, removed)
#   registry_suspend SLUG [REASON]   POST /api/tenants/{id}/suspend with a reason (the API requires one); non-zero unless 200
#   registry_offboard SLUG      POST /api/tenants/{id}/offboard; non-zero unless 200
#   tenant_token SLUG USER      prints a fresh access token of USER for the tenant SLUG: from realm t-<slug> for a realm
#                               tenant (the conformance client the seed made there), else from realm demo with
#                               DEMO_TOKEN_SCOPE="openid organization:<slug>" (an organization member's tenant claims)
#   tenant_token_init REALM...  reads the realms' conformance client secrets once, in the calling shell (tenant_token runs in
#                               a $(...) subshell, which reads them again for every call otherwise)
# Environment: REGISTRY_URL (default http://localhost:$TENANT_REGISTRY_PORT, 18295), TENANCY_AUTH (the base address of
#   Keycloak's realms, such as the gateway's auth host http://auth.localhost:<port>; default
#   http://localhost:$KEYCLOAK_PORT, 18080) and TENANCY_AUTH_RESOLVE (a curl --resolve entry for it), DEMO_USER_PASSWORD.
# A failure prints "registry: <what> answered <status>: <message>" on stderr. No token or secret is ever printed there, and
# none reaches a command line: tokens go to curl in a -K config on stdin. A token, or a request body, is taken into a
# variable and checked before the call it goes into (never substituted inside that call's arguments, where its failure
# would be lost); a caller does the same with tenant_token (t=$(tenant_token ...) || ..., then [ -n "$t" ]).

REGISTRY_URL=${REGISTRY_URL:-http://localhost:${TENANT_REGISTRY_PORT:-18295}}
TENANCY_AUTH=${TENANCY_AUTH:-http://localhost:${KEYCLOAK_PORT:-18080}}
TENANCY_SHARED_REALM=${TENANCY_SHARED_REALM:-demo}
TENANCY_PLATFORM_ADMIN=${TENANCY_PLATFORM_ADMIN:-platform-admin1}

# _tenancy_secret_var REALM: the name of the variable that holds REALM's conformance client secret.
_tenancy_secret_var() { printf '_TENANCY_SECRET_%s' "$(printf '%s' "$1" | tr -c 'A-Za-z0-9\n' '_')"; }

tenant_token_init() {
  local realm
  for realm in "$@"; do
    DEMO_REALM=$realm demo_token_init || { echo "registry: no conformance client secret in realm $realm" >&2; return 1; }
    printf -v "$(_tenancy_secret_var "$realm")" '%s' "$DEMO_TOKEN_SECRET"
  done
}

# _tenancy_token REALM USER [SCOPE]: a fresh access token of USER in REALM.
_tenancy_token() {
  local realm=$1 user=$2 scope=${3:-openid} var
  var=$(_tenancy_secret_var "$realm")
  [ -n "${!var:-}" ] || tenant_token_init "$realm" || return 1
  DEMO_TOKEN_SECRET=${!var} DEMO_REALM=$realm DEMO_TOKEN_SCOPE=$scope \
    DEMO_TOKEN_URL=$TENANCY_AUTH/realms/$realm/protocol/openid-connect/token \
    DEMO_TOKEN_RESOLVE=${TENANCY_AUTH_RESOLVE:-} demo_token "$user"
}

registry_token() { _tenancy_token "$TENANCY_SHARED_REALM" "$TENANCY_PLATFORM_ADMIN"; }

# _registry METHOD PATH [JSON BODY]: one API call with a fresh platform-admin token; the answer on stdout, the status in
# the last line.
_registry() {
  local method=$1 path=$2 body=${3:-} token args
  token=$(registry_token) && [ -n "$token" ] \
    || { echo "registry: no platform-admin token for $TENANCY_PLATFORM_ADMIN" >&2; return 1; }
  args=(-s -X "$method" -w '\n%{http_code}' -K - "$REGISTRY_URL$path")
  [ -z "$body" ] || args+=(-H 'Content-Type: application/json' --data-binary "$body")
  printf 'header = "Authorization: Bearer %s"\n' "$token" | curl "${args[@]}" || printf '\n000'
}

# _registry_expect WANT WHAT METHOD PATH [BODY]: the call's body on stdout when it answered WANT; else the failure line.
_registry_expect() {
  local want=$1 what=$2 answer status body
  shift 2
  answer=$(_registry "$@") || return 1
  status=${answer##*$'\n'}
  body=${answer%$'\n'*}
  if [ "$status" != "$want" ]; then
    echo "registry: $what answered $status: $(printf '%s' "$body" | python3 -c 'import json,sys
try: print(json.load(sys.stdin).get("message", ""))
except Exception: print("")' | head -c 300)" >&2
    return 1
  fi
  printf '%s\n' "$body"
}

registry_get() { _registry_expect 200 "GET /api/tenants/$1" GET "/api/tenants/$1"; }

registry_status() {
  registry_get "$1" | python3 -c 'import json,sys; print(json.load(sys.stdin)["data"]["status"])'
}

registry_suspend() {
  local reason=${2:-tenancy smoke} body
  body=$(python3 -c 'import json,sys; print(json.dumps({"reason": sys.argv[1]}))' "$reason") && [ -n "$body" ] \
    || { echo "registry: could not write the suspend body" >&2; return 1; }
  _registry_expect 200 "POST /api/tenants/$1/suspend" POST "/api/tenants/$1/suspend" "$body" >/dev/null
}

registry_offboard() { _registry_expect 200 "POST /api/tenants/$1/offboard" POST "/api/tenants/$1/offboard" >/dev/null; }

tenant_token() {
  local slug=$1 user=$2 modes
  modes=$(registry_get "$slug" | python3 -c 'import json,sys; print(" ".join(json.load(sys.stdin)["data"]["tenant"]["modes"]))') \
    || return 1
  case " $modes " in
    *" realm "*) _tenancy_token "t-$slug" "$user" ;;
    *) _tenancy_token "$TENANCY_SHARED_REALM" "$user" "openid organization:$slug" ;;
  esac
}
