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
#   With AUDIT_CONSOLE_CLIENT_ID and AUDIT_CONSOLE_BASE_URL both set: audit-role, audit-client.
# Token level (--tokens; dev and staging only, refused when ENVIRONMENT=prod in the file or the
# environment, or when the two differ): the configuration checks, then the test user
# TEST_USERNAME signs in through <SYSTEM_AUDIENCE>-conformance (made by apply-overlay.sh
# --test-client), the gateway client introspects the token, and the user's sessions are ended
# through the admin API (the one change this script makes):
#   token-sub, token-aud, token-roles, token-lifetime, introspection-active,
#   introspection-claims, introspection-after-logout.
# Firebase mode (--firebase): no Keycloak and no overlay file; the claims of a Firebase ID token:
#   firebase-discovery, firebase-iss, firebase-aud, firebase-sub, firebase-roles.
#   The signature is not checked here: the gateway's Firebase adapter verifies it.
#
# Usage: conformance.sh [--env FILE] [--tokens]
#        conformance.sh --firebase PROJECT --token - < token-file
#   --env FILE         the system's overlay file (default ./overlay.env when it exists; the
#                      variables may also all come from the environment; see overlay.env.example).
#                      A variable set in the environment wins over the file; each one that
#                      differs prints "note: <KEY> from the environment overrides <file>"
#   --tokens           the token level as well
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
  echo "usage: $0 [--env FILE] [--tokens]" >&2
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
FB_PROJECT=""
FB_TOKEN=""
FB_TOKEN_SET=0
while [ $# -gt 0 ]; do
  case $1 in
    --env) [ $# -ge 2 ] || usage; ENV_FILE=$2; shift 2 ;;
    --tokens) TOKENS=1; shift ;;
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

if [ -z "$ENV_FILE" ] && [ -f ./overlay.env ]; then ENV_FILE=./overlay.env; fi
if [ -n "$ENV_FILE" ]; then
  load_overlay_env "$ENV_FILE"
else
  KC_ADMIN_REALM=${KC_ADMIN_REALM:-${KC_REALM:-}}
  ROLES=$(lower "${ROLES:-}")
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
    and .directAccessGrantsEnabled == false and .implicitFlowEnabled == false)'; then
  check gateway-client 0 ""
else
  check gateway-client 1 "$GATEWAY_CLIENT_ID must be confidential with standard flow on and direct grants and implicit off"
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
  if jq_ok "$audit" '.[0] | (.publicClient == false and .standardFlowEnabled == true
      and .directAccessGrantsEnabled == false
      and any(.protocolMappers[]?; .protocolMapper == "oidc-usermodel-realm-role-mapper"
        and .config["claim.name"] == "realm_access.roles" and .config["id.token.claim"] == "true"))'; then
    if client_scopes_of "$AUDIT_CONSOLE_CLIENT_ID" | grep -Fxq "$AUD_SCOPE" \
      || admin_get "/clients/$(printf '%s' "$audit" | jq -r '.[0].id')/optional-client-scopes" \
        | jq -e --arg n "$AUD_SCOPE" 'any(.[]; .name == $n)' >/dev/null 2>&1; then
      check audit-client 1 "$AUD_SCOPE must not be a default or optional scope of $AUDIT_CONSOLE_CLIENT_ID (its tokens reach no service)"
    else
      check audit-client 0 ""
    fi
  else
    check audit-client 1 "$AUDIT_CONSOLE_CLIENT_ID must exist, confidential with standard flow on and direct grants off, with a realm-roles mapper for realm_access.roles that has id.token.claim true"
  fi
fi

if jq_ok "$realm" '(.accessTokenLifespan | type) == "number" and .accessTokenLifespan <= 300'; then
  check token-lifespan 0 ""
else
  check token-lifespan 1 "accessTokenLifespan is $(printf '%s' "$realm" | jq -r .accessTokenLifespan), more than 300"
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

[ "$TOKENS" = 1 ] || summary

# --- token level ----------------------------------------------------------------------------------
TOKEN_CHECKS="token-sub token-aud token-roles token-lifetime introspection-active introspection-claims introspection-after-logout"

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
summary
