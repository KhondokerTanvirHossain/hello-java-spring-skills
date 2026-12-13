#!/usr/bin/env bash
# Checks that a Keycloak realm meets the auth contract the overlay (apply-overlay.sh) sets up, or
# that a Firebase ID token carries what the contract asks of it.
#
# Per check one line "ok   <check>" or "FAIL <check>: <detail>", then
# "conformance: <p> passed, <f> failed".
#
# Configuration level (every environment, prod included; it only reads):
#   discovery, key-set, roles-exist, audience-scope, audience-scope-default-gateway,
#   audience-scope-default-mobile, realm-default-scopes, gateway-client, mobile-client,
#   token-lifespan, refresh-rotation, brute-force.
#   With AUDIT_CONSOLE_CLIENT_ID and AUDIT_CONSOLE_BASE_URL both set: audit-role, audit-client (in a
#   tenant realm audit-client also wants the redirect URI <AUDIT_CONSOLE_BASE_URL>/login/oauth2/code/tenant-<TENANT_ID>).
#   With TENANCY=tenant-realm (TENANT_ID, KC_REALM = TENANT_REALM_PREFIX + TENANT_ID): tenant-scope,
#   tenant-mode-clients. With TENANCY=shared-realm: organizations-enabled, organization-tenant-mapper.
#   With --api-client SLUG (and API_CLIENT_ROLES): api-client (the mappers, the service account and its
#   roles, no direct grants).
# Token level (--tokens; dev and staging only, refused when ENVIRONMENT=prod in the file or the
# environment, or when the two differ): the configuration checks, then the test user
# TEST_USERNAME signs in through <SYSTEM_AUDIENCE>-conformance (made by apply-overlay.sh
# --test-client), the gateway client introspects the token, and the user's sessions are ended
# through the admin API (the one change this script makes):
#   token-sub, token-aud, token-roles, token-lifetime, introspection-active,
#   introspection-claims, introspection-after-logout. In a tenant realm also token-tenant-id and
#   token-tenant-mode (tenant_id = TENANT_ID, tenant_mode = realm); with --api-client SLUG also
#   client-token-tenant (client credentials of api-SLUG, the secret read through the admin API:
#   tenant_id = SLUG, tenant_mode = api-client, aud holds SYSTEM_AUDIENCE).
# --each-tenant-realm: lists the realms named TENANT_REALM_PREFIX* (default t-) through the admin API and
#   runs the configuration level on each, with KC_REALM=<realm> and TENANT_ID=<realm minus prefix>.
#   Prints "realm <name>: <p> passed, <f> failed" for each (and the failed checks), then the total line.
# Firebase mode (--firebase): no Keycloak and no overlay file; the claims of a Firebase ID token:
#   firebase-discovery, firebase-iss, firebase-aud, firebase-sub, firebase-roles.
#   The signature is not checked here: the gateway's Firebase adapter verifies it.
#
# Usage: conformance.sh [--env FILE] [--tokens] [--api-client SLUG]
#        conformance.sh [--env FILE] --each-tenant-realm
#        conformance.sh --firebase PROJECT --token - < token-file
#   --env FILE         the system's overlay file (default ./overlay.env when it exists; the
#                      variables may also all come from the environment; see overlay.env.example).
#                      A variable set in the environment wins over the file; each one that
#                      differs prints "note: <KEY> from the environment overrides <file>"
#   --tokens           the token level as well
#   --api-client SLUG  also checks the API client api-SLUG (and with --tokens, its client credentials)
#   --each-tenant-realm  the configuration level on every tenant realm (see above); no --tokens
#   --firebase PROJECT the Firebase project id; never reads an overlay file
#   --token -          reads a Firebase ID token of a user with a role from stdin; use this
#                      form, so the token stays off the command line ("--token TOKEN" also works)
# Environment (never the file): KC_ADMIN_USER and KC_ADMIN_PASSWORD (a realm admin, signed in on
# KC_ADMIN_REALM, default KC_REALM or the file's value); TEST_USER_PASSWORD (the test user's
# password, --tokens only).
# Exit 0 all checks pass; 1 a check failed, or the server or realm could not be read; 2 usage or a
# refused input.
#
# Bash 3.2 compatible; needs curl and jq. Secrets and tokens reach curl on stdin, never on a
# command line, and are never printed.
# shellcheck source-path=SCRIPTDIR

set -u -o pipefail
PROG=conformance
HERE=$(cd "$(dirname "$0")" && pwd) || exit 2
# shellcheck source=overlay-lib.sh
. "$HERE/overlay-lib.sh"

usage() {
  echo "usage: $0 [--env FILE] [--tokens] [--api-client SLUG]" >&2
  echo "       $0 [--env FILE] --each-tenant-realm" >&2
  echo "       $0 --firebase PROJECT --token -   (the token on stdin)" >&2
  exit 2
}

PASSED=0
FAILED=0

# check NAME CONDITION_EXIT DETAIL: records and prints "ok   NAME" (exit 0) or "FAIL NAME: DETAIL".
check() {
  if [ "$2" -eq 0 ]; then
    PASSED=$((PASSED + 1))
    printf 'ok   %s\n' "$1"
  else
    FAILED=$((FAILED + 1))
    printf 'FAIL %s: %s\n' "$1" "$3"
  fi
}

# curl_cfg_escape STRING: escapes a value for a double-quoted curl config string.
curl_cfg_escape() {
  local v=${1//\\/\\\\}
  printf '%s' "${v//\"/\\\"}"
}

# admin_token: prints an access token, by password grant on KC_ADMIN_REALM's admin-cli. The
# credentials go to curl on stdin only. Returns 1 when sign-in fails.
admin_token() {
  local body token
  body=$({
    printf 'url = "%s/realms/%s/protocol/openid-connect/token"\n' "$KC_URL" "$KC_ADMIN_REALM"
    printf 'data-urlencode = "grant_type=password"\ndata-urlencode = "client_id=admin-cli"\n'
    printf 'data-urlencode = "username=%s"\n' "$(curl_cfg_escape "$KC_ADMIN_USER")"
    printf 'data-urlencode = "password=%s"\n' "$(curl_cfg_escape "$KC_ADMIN_PASSWORD")"
  } | curl -sS -f -K - 2>/dev/null) || return 1
  token=$(printf '%s' "$body" | jq -r '.access_token // empty') || return 1
  [ -n "$token" ] || return 1
  printf '%s' "$token"
}

# admin_post PATH: POST <KC_URL>/admin/realms/<KC_REALM>PATH with an empty body. Returns 1 on
# HTTP >= 400 or no answer.
admin_post() {
  local token
  token=$(admin_token) || return 1
  {
    printf 'url = "%s/admin/realms/%s%s"\n' "$KC_URL" "$KC_REALM" "$1"
    printf 'header = "Authorization: Bearer %s"\n' "$token"
    printf 'data = ""\n'
  } | curl -sS -f -o /dev/null -K - 2>/dev/null
}

# admin_get PATH: prints the body of GET <KC_URL>/admin/realms/<KC_REALM>PATH ("" for the realm
# itself). Returns 1 on HTTP >= 400 or no answer.
admin_get() {
  local token
  token=$(admin_token) || return 1
  {
    printf 'url = "%s/admin/realms/%s%s"\n' "$KC_URL" "$KC_REALM" "$1"
    printf 'header = "Authorization: Bearer %s"\n' "$token"
  } | curl -sS -f -K - 2>/dev/null
}

# jwt_payload TOKEN: prints the decoded payload JSON (URL-safe alphabet, padded, then @base64d).
jwt_payload() {
  printf '%s' "$1" | jq -Rr 'split(".")[1] | gsub("-"; "+") | gsub("_"; "/")
    | . + ("=" * ((4 - length % 4) % 4)) | @base64d'
}

# jq_ok JSON FILTER: exit 0 when the filter yields true for the JSON.
jq_ok() {
  printf '%s' "$1" | jq -e "$2" >/dev/null 2>&1
}

# jq_tok JSON FILTER: jq_ok with $a = SYSTEM_AUDIENCE and $r = TEST_ROLE.
jq_tok() {
  printf '%s' "$1" | jq -e --arg a "$SYSTEM_AUDIENCE" --arg r "${TEST_ROLE:-}" "$2" >/dev/null 2>&1
}

# The filters the token level shares between the token and the introspection answer ($a and $r
# are jq variables, set by jq_tok).
# shellcheck disable=SC2016
HAS_AUD='.aud | (if type == "array" then . elif type == "string" then [.] else [] end) | any(.[]; . == $a)'
# shellcheck disable=SC2016
HAS_ROLE='[.realm_access.roles[]? | ascii_downcase] | any(.[]; . == $r)'

# client_scopes_of CLIENT_ID: prints the default client scope names of the client, one per line.
client_scopes_of() {
  local list id
  list=$(admin_get "/clients?clientId=$1") || return 1
  id=$(printf '%s' "$list" | jq -r '.[0].id // empty') || return 1
  [ -n "$id" ] || return 1
  admin_get "/clients/$id/default-client-scopes" | jq -r '.[].name'
}

# --- Firebase mode ------------------------------------------------------------------------------
# firebase_checks PROJECT TOKEN: the Firebase checks, the summary, and the exit.
firebase_checks() {
  local project=$1 token=$2 issuer payload code
  issuer="https://securetoken.google.com/$project"
  code=$(curl -sS -o /dev/null -w '%{http_code}' --max-time 15 "$issuer/.well-known/openid-configuration" 2>/dev/null)
  if [ "$code" = 200 ]; then
    check firebase-discovery 0 ""
  else
    check firebase-discovery 1 "$issuer/.well-known/openid-configuration answered ${code:-nothing}, not 200"
  fi
  payload=$(jwt_payload "$token" 2>/dev/null)
  jq_ok "${payload:-null}" 'type == "object"' || payload='{}'
  if printf '%s' "$payload" | jq -e --arg i "$issuer" '.iss == $i' >/dev/null 2>&1; then
    check firebase-iss 0 ""
  else
    check firebase-iss 1 "iss is $(printf '%s' "$payload" | jq -c '.iss'), not \"$issuer\""
  fi
  if printf '%s' "$payload" | jq -e --arg p "$project" '.aud == $p' >/dev/null 2>&1; then
    check firebase-aud 0 ""
  else
    check firebase-aud 1 "aud is $(printf '%s' "$payload" | jq -c '.aud'), not \"$project\""
  fi
  if jq_ok "$payload" '.sub | type == "string" and length > 0'; then
    check firebase-sub 0 ""
  else
    check firebase-sub 1 "sub is missing or empty"
  fi
  if jq_ok "$payload" '.roles | type == "array" and length > 0'; then
    check firebase-roles 0 ""
  else
    check firebase-roles 1 "roles is not a non-empty list (set it with the role tool)"
  fi
  echo "note: the token's signature is not checked here; the gateway's Firebase adapter verifies it"
  summary
}

# summary: prints the totals and exits 0 when nothing failed, else 1.
summary() {
  printf 'conformance: %s passed, %s failed\n' "$PASSED" "$FAILED"
  [ "$FAILED" -eq 0 ] || exit 1
  exit 0
}

# --- arguments and variables ------------------------------------------------------------------
ENV_FILE=""
TOKENS=0
EACH=0
API_SLUG=""
FB_PROJECT=""
FB_TOKEN=""
FB_TOKEN_SET=0
while [ $# -gt 0 ]; do
  case $1 in
    --env) [ $# -ge 2 ] || usage; ENV_FILE=$2; shift 2 ;;
    --tokens) TOKENS=1; shift ;;
    --each-tenant-realm) EACH=1; shift ;;
    --api-client) [ $# -ge 2 ] || usage; API_SLUG=$2; shift 2 ;;
    --firebase) [ $# -ge 2 ] || usage; FB_PROJECT=$2; shift 2 ;;
    --token) [ $# -ge 2 ] || usage; FB_TOKEN=$2; FB_TOKEN_SET=1; shift 2 ;;
    *) usage ;;
  esac
done

# Firebase mode never reads an overlay file, even when --env is given.
if [ -n "$FB_PROJECT" ] || [ "$FB_TOKEN_SET" = 1 ]; then
  if [ -z "$FB_PROJECT" ] || [ "$FB_TOKEN_SET" = 0 ] || [ "$TOKENS" = 1 ]; then usage; fi
  printf '%s\n' "$FB_PROJECT" | LC_ALL=C grep -Eq '^[a-z][a-z0-9-]*$' \
    || die 2 "the Firebase project id '$FB_PROJECT' must match ^[a-z][a-z0-9-]*\$"
  if [ "$FB_TOKEN" = - ]; then
    IFS= read -r FB_TOKEN || [ -n "$FB_TOKEN" ] || die 2 "--token -: nothing on stdin"
  fi
  trim_var FB_TOKEN
  [ -n "$FB_TOKEN" ] || die 2 "--token is empty"
  command -v jq >/dev/null 2>&1 || die 2 "jq is not installed"
  command -v curl >/dev/null 2>&1 || die 2 "curl is not installed"
  firebase_checks "$FB_PROJECT" "$FB_TOKEN"
fi

if [ "$EACH" = 1 ] && { [ "$TOKENS" = 1 ] || [ -n "$API_SLUG" ]; }; then usage; fi

if [ -z "$ENV_FILE" ] && [ -f ./overlay.env ]; then ENV_FILE=./overlay.env; fi
if [ -n "$ENV_FILE" ]; then
  load_overlay_env "$ENV_FILE"
else
  KC_ADMIN_REALM=${KC_ADMIN_REALM:-${KC_REALM:-}}
  ROLES=$(lower "${ROLES:-}")
fi

# --each-tenant-realm: every realm named TENANT_REALM_PREFIX* gets the configuration level, run as this
# script again with KC_REALM and TENANT_ID set (so each realm's own failures name themselves).
admin_realms() {
  local token
  token=$(admin_token) || return 1
  {
    printf 'url = "%s/admin/realms?briefRepresentation=true"\n' "$KC_URL"
    printf 'header = "Authorization: Bearer %s"\n' "$token"
  } | curl -sS -f -K - 2>/dev/null
}

each_tenant_realm() {
  local prefix=${TENANT_REALM_PREFIX:-t-} names name out p f line
  require_vars KC_URL KC_ADMIN_USER KC_ADMIN_PASSWORD KC_ADMIN_REALM
  KC_URL=${KC_URL%/}
  command -v jq >/dev/null 2>&1 || die 2 "jq is not installed"
  command -v curl >/dev/null 2>&1 || die 2 "curl is not installed"
  names=$(admin_realms | jq -r --arg p "$prefix" '.[].realm | select(startswith($p) and length > ($p | length))' | sort) \
    || die 1 "cannot list the realms at $KC_URL (admin realm $KC_ADMIN_REALM)"
  if [ -z "$names" ]; then
    check tenant-realms 1 "no realm is named $prefix*"
    summary
  fi
  while IFS= read -r name; do
    out=$(env KC_REALM="$name" TENANT_ID="${name#"$prefix"}" TENANCY=tenant-realm bash "$0" ${ENV_FILE:+--env "$ENV_FILE"} </dev/null 2>&1)
    line=$(printf '%s\n' "$out" | grep -E '^conformance: [0-9]+ passed, [0-9]+ failed$' | tail -n 1)
    if [ -z "$line" ]; then
      printf 'realm %s: 0 passed, 1 failed\n' "$name"
      printf '%s\n' "$out" | grep -E '^FAIL ' | head -n 3 | sed 's/^/  /'
      FAILED=$((FAILED + 1))
      continue
    fi
    p=$(printf '%s' "$line" | sed -E 's/^conformance: ([0-9]+) passed, ([0-9]+) failed$/\1/')
    f=$(printf '%s' "$line" | sed -E 's/^conformance: ([0-9]+) passed, ([0-9]+) failed$/\2/')
    printf 'realm %s: %s passed, %s failed\n' "$name" "$p" "$f"
    printf '%s\n' "$out" | grep -E '^FAIL ' | sed 's/^/  /'
    PASSED=$((PASSED + p))
    FAILED=$((FAILED + f))
  done <<<"$names"
  summary
}

if [ "$EACH" = 1 ]; then
  [ -n "${KC_ADMIN_REALM:-}" ] || KC_ADMIN_REALM=${KC_REALM:-}
  each_tenant_realm
fi

# The token level makes a test user sign in: never in prod, refused before any call. Prod in the
# file or in the environment refuses it, and so does a file and environment that disagree.
if [ "$TOKENS" = 1 ]; then
  refuse_prod "the token level"
  case ${ENVIRONMENT:-} in
    dev | staging) ;;
    *) die 2 "the token level needs ENVIRONMENT dev or staging, not '${ENVIRONMENT:-}'" ;;
  esac
  require_vars TEST_USER_PASSWORD
fi
require_vars KC_URL KC_REALM SYSTEM_AUDIENCE ROLES GATEWAY_CLIENT_ID MOBILE_CLIENT_ID
audit_console_check
registry_console_check
require_vars KC_ADMIN_USER KC_ADMIN_PASSWORD
KC_URL=${KC_URL%/}
printf '%s\n' "$SYSTEM_AUDIENCE" | LC_ALL=C grep -Eq '^[a-z][a-z0-9-]*$' \
  || die 2 "SYSTEM_AUDIENCE '$SYSTEM_AUDIENCE' must match ^[a-z][a-z0-9-]*\$"
case $KC_URL in
  http://?* | https://?*) ;;
  *) die 2 "KC_URL must start with http:// or https://" ;;
esac
case $KC_REALM in
  */* | *[[:space:]]*) die 2 "KC_REALM '$KC_REALM' is not a realm name" ;;
esac
command -v jq >/dev/null 2>&1 || die 2 "jq is not installed"
command -v curl >/dev/null 2>&1 || die 2 "curl is not installed"

AUD_SCOPE="$SYSTEM_AUDIENCE-audience"
test_user_defaults
tenancy_check 0
TENANT_SCOPE="$SYSTEM_AUDIENCE-tenant"
if [ -n "$API_SLUG" ]; then
  slug_ok "$API_SLUG" || die 2 "--api-client: '$API_SLUG' must match [a-z][a-z0-9-]{1,30}"
  [ "$TENANCY" != tenant-realm ] || [ "$API_SLUG" = "$TENANT_ID" ] \
    || die 2 "--api-client $API_SLUG must equal TENANT_ID ($TENANT_ID) with TENANCY=tenant-realm"
  API_CLIENT_ROLES=$(lower "${API_CLIENT_ROLES:-}")
  [ -n "$API_CLIENT_ROLES" ] || die 2 "API_CLIENT_ROLES is not set (--api-client needs it)"
fi

# --- discovery and key set (public) -------------------------------------------------------------
disc=$(curl -sS -f "$KC_URL/realms/$KC_REALM/.well-known/openid-configuration" 2>/dev/null)
rc=$?
if [ "$rc" -eq 0 ] && jq_ok "$disc" '.issuer | type == "string" and length > 0'; then
  check discovery 0 ""
else
  check discovery 1 "$KC_URL/realms/$KC_REALM/.well-known/openid-configuration gave no issuer"
fi
jwks_uri=$(printf '%s' "$disc" | jq -r '.jwks_uri // empty' 2>/dev/null)
jwks=""
[ -z "$jwks_uri" ] || jwks=$(curl -sS -f "$jwks_uri" 2>/dev/null)
if jq_ok "${jwks:-null}" '[.keys[]? | select(.alg == "RS256")] | length >= 1'; then
  check key-set 0 ""
else
  check key-set 1 "the key set at '${jwks_uri:-(no jwks_uri)}' holds no RS256 key"
fi

# --- admin reads --------------------------------------------------------------------------------
admin_token >/dev/null || die 1 "cannot sign in to $KC_URL (admin realm $KC_ADMIN_REALM)"
realm=$(admin_get "") || die 1 "realm '$KC_REALM' cannot be read at $KC_URL"

roles=$(admin_get "/roles?max=1000") || roles='[]'
missing=""
for role in $(split_list "$ROLES" | tr '\n' ' '); do
  printf '%s' "$roles" | jq -e --arg r "$role" 'any(.[]; (.name | ascii_downcase) == $r)' >/dev/null 2>&1 \
    || missing="$missing $role"
done
if [ -z "$missing" ]; then check roles-exist 0 ""; else check roles-exist 1 "missing realm roles:$missing"; fi

scopes=$(admin_get "/client-scopes") || scopes='[]'
# Both audiences, each from its own mapper, in the access token and in introspection:
# SYSTEM_AUDIENCE for the services, the gateway client for its introspection calls. The first
# mapper carries no client audience, so the two are distinct mappers.
# shellcheck disable=SC2016 # jq variables
AUD_MAPPERS='any(.[]; .name == $n
  and any(.protocolMappers[]?; .config["included.custom.audience"] == $a
    and (.config["included.client.audience"] // "") == ""
    and .config["access.token.claim"] == "true" and .config["introspection.token.claim"] == "true")
  and any(.protocolMappers[]?; .config["included.client.audience"] == $g
    and .config["access.token.claim"] == "true" and .config["introspection.token.claim"] == "true"))'
if printf '%s' "$scopes" | jq -e --arg n "$AUD_SCOPE" --arg a "$SYSTEM_AUDIENCE" --arg g "$GATEWAY_CLIENT_ID" \
  "$AUD_MAPPERS" >/dev/null 2>&1; then
  check audience-scope 0 ""
else
  check audience-scope 1 "client scope $AUD_SCOPE is missing, or lacks one mapper for audience $SYSTEM_AUDIENCE (and no client audience) and another for the client $GATEWAY_CLIENT_ID, each in the access token and introspection"
fi

for pair in "gateway:$GATEWAY_CLIENT_ID" "mobile:$MOBILE_CLIENT_ID"; do
  kind=${pair%%:*}
  cid=${pair#*:}
  if client_scopes_of "$cid" | grep -Fxq "$AUD_SCOPE"; then
    check "audience-scope-default-$kind" 0 ""
  else
    check "audience-scope-default-$kind" 1 "$AUD_SCOPE is not a default client scope of $cid"
  fi
done

realm_defaults=$(admin_get "/default-default-client-scopes") || realm_defaults='[]'
if printf '%s' "$realm_defaults" | jq -e 'map(.name) | (index("basic") != null and index("roles") != null)' >/dev/null 2>&1; then
  check realm-default-scopes 0 ""
else
  check realm-default-scopes 1 "basic and roles are not both realm default scopes"
fi

gw=$(admin_get "/clients?clientId=$GATEWAY_CLIENT_ID") || gw='[]'
if jq_ok "$gw" '.[0] | (.publicClient == false and .standardFlowEnabled == true
    and .directAccessGrantsEnabled == false and .implicitFlowEnabled == false and .serviceAccountsEnabled == false
    and .attributes["pkce.code.challenge.method"] == "S256")'; then
  check gateway-client 0 ""
else
  check gateway-client 1 "$GATEWAY_CLIENT_ID must be confidential with standard flow on, PKCE S256, and direct grants, implicit and service accounts off"
fi

mob=$(admin_get "/clients?clientId=$MOBILE_CLIENT_ID") || mob='[]'
if jq_ok "$mob" '.[0] | (.publicClient == true and .attributes["pkce.code.challenge.method"] == "S256"
    and .directAccessGrantsEnabled == false and .implicitFlowEnabled == false)'; then
  check mobile-client 0 ""
else
  check mobile-client 1 "$MOBILE_CLIENT_ID must be public with PKCE S256 and direct grants and implicit off"
fi

if [ "$AUDIT_CONSOLE" = 1 ]; then
  if printf '%s' "$roles" | jq -e 'any(.[]; (.name | ascii_downcase) == "auditor")' >/dev/null 2>&1; then
    check audit-role 0 ""
  else
    check audit-role 1 "the realm role auditor is missing"
  fi
  audit=$(admin_get "/clients?clientId=$AUDIT_CONSOLE_CLIENT_ID") || audit='[]'
  # In a tenant realm the console's registration is tenant-<TENANT_ID>, so its redirect URI ends in that.
  audit_tenant_uri="${AUDIT_CONSOLE_BASE_URL%/}/login/oauth2/code/tenant-${TENANT_ID:-}"
  if jq_ok "$audit" '.[0] | (.publicClient == false and .standardFlowEnabled == true
      and .directAccessGrantsEnabled == false and .implicitFlowEnabled == false and .serviceAccountsEnabled == false
      and .attributes["pkce.code.challenge.method"] == "S256"
      and any(.protocolMappers[]?; .protocolMapper == "oidc-usermodel-realm-role-mapper"
        and .config["claim.name"] == "realm_access.roles" and .config["id.token.claim"] == "true"))'; then
    if client_scopes_of "$AUDIT_CONSOLE_CLIENT_ID" | grep -Fxq "$AUD_SCOPE" \
      || admin_get "/clients/$(printf '%s' "$audit" | jq -r '.[0].id')/optional-client-scopes" \
        | jq -e --arg n "$AUD_SCOPE" 'any(.[]; .name == $n)' >/dev/null 2>&1; then
      check audit-client 1 "$AUD_SCOPE must not be a default or optional scope of $AUDIT_CONSOLE_CLIENT_ID (its tokens reach no service)"
    elif [ "$TENANCY" = tenant-realm ] && ! printf '%s' "$audit" | jq -e --arg u "$audit_tenant_uri" \
      '.[0].redirectUris // [] | index($u) != null' >/dev/null 2>&1; then
      check audit-client 1 "$AUDIT_CONSOLE_CLIENT_ID lacks the redirect URI $audit_tenant_uri (the console signs this tenant's auditors in through tenant-$TENANT_ID; run the overlay on the realm)"
    else
      check audit-client 0 ""
    fi
  else
    check audit-client 1 "$AUDIT_CONSOLE_CLIENT_ID must exist, confidential with standard flow on, PKCE S256, direct grants, implicit and service accounts off, with a realm-roles mapper for realm_access.roles that has id.token.claim true"
  fi
fi

# The registry console: the sign-in of platform-admin, who creates and offboards tenants. As the audit console's client,
# except that its user's token calls the registry's API, so the audience scope is required as a default scope.
if [ "$REGISTRY_CONSOLE" = 1 ]; then
  if printf '%s' "$roles" | jq -e 'any(.[]; (.name | ascii_downcase) == "platform-admin")' >/dev/null 2>&1; then
    check registry-role 0 ""
  else
    check registry-role 1 "the realm role platform-admin is missing"
  fi
  registry=$(admin_get "/clients?clientId=$REGISTRY_CONSOLE_CLIENT_ID") || registry='[]'
  if jq_ok "$registry" '.[0] | (.publicClient == false and .standardFlowEnabled == true
      and .directAccessGrantsEnabled == false and .implicitFlowEnabled == false and .serviceAccountsEnabled == false
      and .attributes["pkce.code.challenge.method"] == "S256"
      and any(.protocolMappers[]?; .protocolMapper == "oidc-usermodel-realm-role-mapper"
        and .config["claim.name"] == "realm_access.roles" and .config["id.token.claim"] == "true"))'; then
    if client_scopes_of "$REGISTRY_CONSOLE_CLIENT_ID" | grep -Fxq "$AUD_SCOPE"; then
      check registry-client 0 ""
    else
      check registry-client 1 "$AUD_SCOPE is not a default scope of $REGISTRY_CONSOLE_CLIENT_ID (its users' tokens would carry no aud for the registry)"
    fi
  else
    check registry-client 1 "$REGISTRY_CONSOLE_CLIENT_ID must exist, confidential with standard flow on, PKCE S256, direct grants, implicit and service accounts off, with a realm-roles mapper for realm_access.roles that has id.token.claim true"
  fi
fi

# A client's own access.token.lifespan overrides the realm's (-1: until the session's maximum), so the clients whose
# tokens reach the services or a console are read too.
long_clients=""
for cid in "$GATEWAY_CLIENT_ID" "$MOBILE_CLIENT_ID" ${AUDIT_CONSOLE_CLIENT_ID:+"$AUDIT_CONSOLE_CLIENT_ID"} \
  ${REGISTRY_CONSOLE_CLIENT_ID:+"$REGISTRY_CONSOLE_CLIENT_ID"} ${API_SLUG:+"api-$API_SLUG"}; do
  admin_get "/clients?clientId=$cid" | jq -e '(.[0].attributes["access.token.lifespan"] // "") as $l
    | $l == "" or (($l | tonumber) as $n | $n > 0 and $n <= 300)' >/dev/null 2>&1 || long_clients="$long_clients $cid"
done
if ! jq_ok "$realm" '(.accessTokenLifespan | type) == "number" and .accessTokenLifespan <= 300'; then
  check token-lifespan 1 "accessTokenLifespan is $(printf '%s' "$realm" | jq -r .accessTokenLifespan), more than 300"
elif [ -n "$long_clients" ]; then
  check token-lifespan 1 "a client-level access.token.lifespan that is not 1 to 300 (or absent) on:$long_clients"
else
  check token-lifespan 0 ""
fi
if jq_ok "$realm" '.revokeRefreshToken == true and .refreshTokenMaxReuse == 0'; then
  check refresh-rotation 0 ""
else
  check refresh-rotation 1 "revokeRefreshToken must be true and refreshTokenMaxReuse 0"
fi
if jq_ok "$realm" '.bruteForceProtected == true'; then
  check brute-force 0 ""
else
  check brute-force 1 "brute-force detection is off"
fi

# --- tenancy ------------------------------------------------------------------------------------
# client_optional_or_default CLIENT_ID SCOPE: exit 0 when the scope is a default or optional scope of the client.
client_optional_or_default() {
  local id
  id=$(admin_get "/clients?clientId=$1" | jq -r '.[0].id // empty')
  [ -n "$id" ] || return 1
  { admin_get "/clients/$id/default-client-scopes"; admin_get "/clients/$id/optional-client-scopes"; } \
    | jq -es --arg n "$2" 'any(.[][]; .name == $n)' >/dev/null 2>&1
}

# client_exists CLIENT_ID: exit 0 when the realm has the client.
client_exists() {
  admin_get "/clients?clientId=$1" | jq -e 'length > 0' >/dev/null 2>&1
}

# The claims every tenant mapper must set: access token, ID token and introspection.
# shellcheck disable=SC2016 # jq variables
TENANT_CLAIMS='.config["access.token.claim"] == "true" and .config["id.token.claim"] == "true"
  and .config["introspection.token.claim"] == "true"'

if [ "$TENANCY" = tenant-realm ]; then
  # shellcheck disable=SC2016 # jq variables
  if printf '%s' "$scopes" | jq -e --arg n "$TENANT_SCOPE" --arg t "$TENANT_ID" \
    "any(.[]; .name == \$n and any(.protocolMappers[]?; .protocolMapper == \"oidc-hardcoded-claim-mapper\"
      and .config[\"claim.name\"] == \"tenant_id\" and .config[\"claim.value\"] == \$t and ($TENANT_CLAIMS)))" >/dev/null 2>&1; then
    missing=""
    printf '%s' "$realm_defaults" | jq -e --arg n "$TENANT_SCOPE" 'any(.[]; .name == $n)' >/dev/null 2>&1 \
      || missing="$missing realm-default"
    for cid in "$GATEWAY_CLIENT_ID" "$MOBILE_CLIENT_ID" ${AUDIT_CONSOLE_CLIENT_ID:+"$AUDIT_CONSOLE_CLIENT_ID"} "$TEST_CLIENT_ID"; do
      if [ "$cid" = "$TEST_CLIENT_ID" ] && ! client_exists "$cid"; then continue; fi
      client_scopes_of "$cid" | grep -Fxq "$TENANT_SCOPE" || missing="$missing $cid"
    done
    if [ -z "$missing" ]; then
      check tenant-scope 0 ""
    else
      check tenant-scope 1 "$TENANT_SCOPE is not a default scope of:$missing"
    fi
  else
    check tenant-scope 1 "client scope $TENANT_SCOPE is missing, or lacks a hardcoded tenant_id mapper with value $TENANT_ID in the access token, ID token and introspection"
  fi
  missing=""
  for cid in "$GATEWAY_CLIENT_ID" "$MOBILE_CLIENT_ID" ${AUDIT_CONSOLE_CLIENT_ID:+"$AUDIT_CONSOLE_CLIENT_ID"} "$TEST_CLIENT_ID"; do
    if [ "$cid" = "$TEST_CLIENT_ID" ] && ! client_exists "$cid"; then continue; fi
    # shellcheck disable=SC2016 # jq variables
    admin_get "/clients?clientId=$cid" | jq -e "any(.[0].protocolMappers[]?; .protocolMapper == \"oidc-hardcoded-claim-mapper\"
      and .config[\"claim.name\"] == \"tenant_mode\" and .config[\"claim.value\"] == \"realm\" and ($TENANT_CLAIMS))" >/dev/null 2>&1 \
      || missing="$missing $cid"
  done
  if [ -z "$missing" ]; then
    check tenant-mode-clients 0 ""
  else
    check tenant-mode-clients 1 "no hardcoded tenant_mode=realm mapper (access token, ID token, introspection) on:$missing"
  fi
fi

if [ "$TENANCY" = shared-realm ]; then
  if jq_ok "$realm" '.organizationsEnabled == true'; then
    check organizations-enabled 0 ""
  else
    check organizations-enabled 1 "organizationsEnabled is not true"
  fi
  # shellcheck disable=SC2016 # jq variables
  if printf '%s' "$scopes" | jq -e "any(.[]; .name == \"organization\"
      and any(.protocolMappers[]?; .name == \"tenant_id\" and .protocolMapper == \"oidc-organization-membership-mapper\"
        and .config[\"claim.name\"] == \"tenant_id\" and .config[\"multivalued\"] == \"false\" and ($TENANT_CLAIMS))
      and any(.protocolMappers[]?; .protocolMapper == \"oidc-hardcoded-claim-mapper\" and .config[\"claim.name\"] == \"tenant_mode\"
        and .config[\"claim.value\"] == \"organization\" and ($TENANT_CLAIMS))
      and any(.protocolMappers[]?; .name == \"organization\" and .protocolMapper == \"oidc-organization-membership-mapper\"
        and .config[\"claim.name\"] == \"organization\" and .config[\"multivalued\"] == \"true\"
        and .config[\"addOrganizationId\"] == \"true\" and ($TENANT_CLAIMS)))" >/dev/null 2>&1; then
    missing=""
    for cid in "$GATEWAY_CLIENT_ID" "$MOBILE_CLIENT_ID" ${AUDIT_CONSOLE_CLIENT_ID:+"$AUDIT_CONSOLE_CLIENT_ID"}; do
      client_optional_or_default "$cid" organization || missing="$missing $cid"
    done
    if [ -z "$missing" ]; then
      check organization-tenant-mapper 0 ""
    else
      check organization-tenant-mapper 1 "the scope organization is not a scope of:$missing"
    fi
  else
    check organization-tenant-mapper 1 "the client scope organization is missing, or lacks the tenant_id (single-valued), tenant_mode=organization or organization (multivalued, with ids) mapper, each in the access token, ID token and introspection"
  fi
fi

if [ -n "$API_SLUG" ]; then
  api=$(admin_get "/clients?clientId=api-$API_SLUG") || api='[]'
  api_id=$(printf '%s' "$api" | jq -r '.[0].id // empty')
  api_ok=1
  # shellcheck disable=SC2016 # jq variables
  if printf '%s' "$api" | jq -e --arg s "$API_SLUG" "
      .[0] | (.publicClient == false and .serviceAccountsEnabled == true and .directAccessGrantsEnabled == false
        and .standardFlowEnabled == false and .implicitFlowEnabled == false
        and any(.protocolMappers[]?; .name == \"tenant_id\" and .protocolMapper == \"oidc-hardcoded-claim-mapper\"
          and .config[\"claim.value\"] == \$s and ($TENANT_CLAIMS))
        and any(.protocolMappers[]?; .name == \"tenant_mode\" and .protocolMapper == \"oidc-hardcoded-claim-mapper\"
          and .config[\"claim.value\"] == \"api-client\" and ($TENANT_CLAIMS)))" >/dev/null 2>&1; then
    sa=$(admin_get "/clients/$api_id/service-account-user") || sa='{}'
    sa_id=$(printf '%s' "$sa" | jq -r '.id // empty')
    sa_roles='[]'
    [ -z "$sa_id" ] || sa_roles=$(admin_get "/users/$sa_id/role-mappings/realm") || sa_roles='[]'
    missing=""
    for role in $(split_list "$API_CLIENT_ROLES" | tr '\n' ' '); do
      printf '%s' "$sa_roles" | jq -e --arg r "$role" 'any(.[]; (.name | ascii_downcase) == $r)' >/dev/null 2>&1 \
        || missing="$missing $role"
    done
    if [ -z "$sa_id" ]; then
      check api-client 1 "api-$API_SLUG has no service account user"
    elif [ -n "$missing" ]; then
      check api-client 1 "the service account of api-$API_SLUG lacks the realm roles:$missing"
    else
      check api-client 0 ""
    fi
  else
    check api-client 1 "api-$API_SLUG must exist, confidential, with a service account, no standard flow, implicit flow or direct grants, and hardcoded tenant_id=$API_SLUG and tenant_mode=api-client mappers (access token, ID token, introspection)"
  fi
fi

[ "$TOKENS" = 1 ] || summary

# --- token level ----------------------------------------------------------------------------------
TOKEN_CHECKS="token-sub token-aud token-roles token-lifetime introspection-active introspection-claims introspection-after-logout"
[ "$TENANCY" != tenant-realm ] || TOKEN_CHECKS="$TOKEN_CHECKS token-tenant-id token-tenant-mode"
[ -z "$API_SLUG" ] || TOKEN_CHECKS="$TOKEN_CHECKS client-token-tenant"

# fail_tokens DETAIL: every token check fails with DETAIL, then the summary.
fail_tokens() {
  local c
  for c in $TOKEN_CHECKS; do check "$c" 1 "$1"; done
  summary
}

# client_secret CLIENT_ID: prints the client's secret (never shown). Returns 1 when unreadable.
client_secret() {
  local list id
  list=$(admin_get "/clients?clientId=$1") || return 1
  id=$(printf '%s' "$list" | jq -r '.[0].id // empty') || return 1
  [ -n "$id" ] || return 1
  admin_get "/clients/$id/client-secret" | jq -r '.value // empty'
}

# introspect: prints the gateway client's introspection answer for ACCESS_TOKEN ("{}" on none).
introspect() {
  local answer
  answer=$({
    printf 'url = "%s/realms/%s/protocol/openid-connect/token/introspect"\n' "$KC_URL" "$KC_REALM"
    printf 'data-urlencode = "client_id=%s"\n' "$(curl_cfg_escape "$GATEWAY_CLIENT_ID")"
    printf 'data-urlencode = "client_secret=%s"\n' "$(curl_cfg_escape "$GATEWAY_SECRET")"
    printf 'data-urlencode = "token=%s"\n' "$ACCESS_TOKEN"
  } | curl -sS -f -K - 2>/dev/null)
  jq_ok "${answer:-null}" 'type == "object"' || answer='{}'
  printf '%s' "$answer"
}

TEST_SECRET=$(client_secret "$TEST_CLIENT_ID")
[ -n "$TEST_SECRET" ] || fail_tokens "client $TEST_CLIENT_ID has no readable secret (run apply-overlay.sh --test-client)"
GATEWAY_SECRET=$(client_secret "$GATEWAY_CLIENT_ID")

# The test user signs in: a password grant with scope openid on the test client.
answer=$({
  printf 'url = "%s/realms/%s/protocol/openid-connect/token"\n' "$KC_URL" "$KC_REALM"
  printf 'data-urlencode = "grant_type=password"\ndata-urlencode = "scope=openid"\n'
  printf 'data-urlencode = "client_id=%s"\n' "$(curl_cfg_escape "$TEST_CLIENT_ID")"
  printf 'data-urlencode = "client_secret=%s"\n' "$(curl_cfg_escape "$TEST_SECRET")"
  printf 'data-urlencode = "username=%s"\n' "$(curl_cfg_escape "$TEST_USERNAME")"
  printf 'data-urlencode = "password=%s"\n' "$(curl_cfg_escape "$TEST_USER_PASSWORD")"
} | curl -sS -K - 2>/dev/null)
ACCESS_TOKEN=$(printf '%s' "$answer" | jq -r '.access_token // empty' 2>/dev/null)
if [ -z "$ACCESS_TOKEN" ]; then
  reason=$(printf '%s' "$answer" | jq -r '.error_description // .error // empty' 2>/dev/null)
  fail_tokens "user $TEST_USERNAME cannot sign in through $TEST_CLIENT_ID: ${reason:-no answer}"
fi
payload=$(jwt_payload "$ACCESS_TOKEN" 2>/dev/null)
jq_ok "${payload:-null}" 'type == "object"' || payload='{}'

if jq_tok "$payload" '.sub | type == "string" and length > 0'; then
  check token-sub 0 ""
else
  check token-sub 1 "the access token has no sub (is basic a default scope?)"
fi
if jq_tok "$payload" "$HAS_AUD"; then
  check token-aud 0 ""
else
  check token-aud 1 "aud $(printf '%s' "$payload" | jq -c '.aud') does not contain $SYSTEM_AUDIENCE"
fi
if jq_tok "$payload" "$HAS_ROLE"; then
  check token-roles 0 ""
else
  check token-roles 1 "realm_access.roles does not hold $TEST_ROLE"
fi
if jq_tok "$payload" '(.exp | type) == "number" and (.iat | type) == "number" and .exp - .iat <= 300'; then
  check token-lifetime 0 ""
else
  check token-lifetime 1 "exp - iat is $(printf '%s' "$payload" | jq -c '.exp - .iat' 2>/dev/null), more than 300"
fi

if [ "$TENANCY" = tenant-realm ]; then
  if printf '%s' "$payload" | jq -e --arg t "$TENANT_ID" '.tenant_id == $t' >/dev/null 2>&1; then
    check token-tenant-id 0 ""
  else
    check token-tenant-id 1 "tenant_id is $(printf '%s' "$payload" | jq -c '.tenant_id'), not \"$TENANT_ID\""
  fi
  if jq_ok "$payload" '.tenant_mode == "realm"'; then
    check token-tenant-mode 0 ""
  else
    check token-tenant-mode 1 "tenant_mode is $(printf '%s' "$payload" | jq -c '.tenant_mode'), not \"realm\""
  fi
fi

intro=$(introspect)
if jq_ok "$intro" '.active == true'; then
  check introspection-active 0 ""
else
  check introspection-active 1 "introspection with $GATEWAY_CLIENT_ID did not answer active: true"
fi
if jq_tok "$intro" ".active == true and ($HAS_AUD) and ($HAS_ROLE)"; then
  check introspection-claims 0 ""
else
  check introspection-claims 1 "the introspection answer lacks aud $SYSTEM_AUDIENCE or realm role $TEST_ROLE"
fi

# Ends every session of the test user; the same token must then be inactive. An "inactive" proves
# nothing unless the token was active before.
users=$(admin_get "/users?username=$TEST_USERNAME&exact=true") || users='[]'
user_id=$(printf '%s' "$users" | jq -r '.[0].id // empty' 2>/dev/null)
if ! jq_ok "$intro" '.active == true'; then
  check introspection-after-logout 1 "the token was not active before the logout, so an inactive answer proves nothing"
elif [ -z "$user_id" ] || ! admin_post "/users/$user_id/logout"; then
  check introspection-after-logout 1 "the sessions of $TEST_USERNAME could not be ended"
elif jq_ok "$(introspect)" '.active == false'; then
  check introspection-after-logout 0 ""
else
  check introspection-after-logout 1 "introspection still answers active after the sessions of $TEST_USERNAME were ended"
fi

# The API client signs in with client credentials; its secret is read through the admin API.
if [ -n "$API_SLUG" ]; then
  api_secret=$(client_secret "api-$API_SLUG")
  if [ -z "$api_secret" ]; then
    check client-token-tenant 1 "client api-$API_SLUG has no readable secret (private-key-jwt clients have none)"
  else
    answer=$({
      printf 'url = "%s/realms/%s/protocol/openid-connect/token"\n' "$KC_URL" "$KC_REALM"
      printf 'data-urlencode = "grant_type=client_credentials"\n'
      printf 'data-urlencode = "client_id=%s"\n' "$(curl_cfg_escape "api-$API_SLUG")"
      printf 'data-urlencode = "client_secret=%s"\n' "$(curl_cfg_escape "$api_secret")"
    } | curl -sS -K - 2>/dev/null)
    api_token=$(printf '%s' "$answer" | jq -r '.access_token // empty' 2>/dev/null)
    if [ -z "$api_token" ]; then
      check client-token-tenant 1 "api-$API_SLUG cannot sign in: $(printf '%s' "$answer" | jq -r '.error_description // .error // "no answer"' 2>/dev/null)"
    else
      payload=$(jwt_payload "$api_token" 2>/dev/null)
      jq_ok "${payload:-null}" 'type == "object"' || payload='{}'
      if printf '%s' "$payload" | jq -e --arg s "$API_SLUG" --arg a "$SYSTEM_AUDIENCE" "(.tenant_id == \$s) and (.tenant_mode == \"api-client\") and ($HAS_AUD)" >/dev/null 2>&1; then
        check client-token-tenant 0 ""
      else
        check client-token-tenant 1 "the token of api-$API_SLUG has tenant_id $(printf '%s' "$payload" | jq -c '.tenant_id'), tenant_mode $(printf '%s' "$payload" | jq -c '.tenant_mode'), aud $(printf '%s' "$payload" | jq -c '.aud'); expected $API_SLUG, api-client and aud $SYSTEM_AUDIENCE"
      fi
    fi
  fi
fi
summary
