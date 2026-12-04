#!/usr/bin/env bash
# Checks that a Keycloak realm meets the auth contract the overlay (apply-overlay.sh) sets up.
# Read-only: it only reads, and changes nothing.
#
# Configuration level, per check one line "ok   <check>" or "FAIL <check>: <detail>":
#   discovery, key-set, roles-exist, audience-scope, audience-scope-default-gateway,
#   audience-scope-default-mobile, realm-default-scopes, gateway-client, mobile-client,
#   token-lifespan, refresh-rotation, brute-force.
# Then "conformance: <p> passed, <f> failed".
#
# Usage: conformance.sh [--env FILE]
#   --env FILE   the system's overlay file (default ./overlay.env when it exists; the variables
#                may also all come from the environment; see overlay.env.example)
# Environment (never the file): KC_ADMIN_USER and KC_ADMIN_PASSWORD (a realm admin, signed in on
# KC_ADMIN_REALM, default master or the file's value).
# Exit 0 all checks pass; 1 a check failed, or the server or realm could not be read; 2 usage or a
# refused input.
#
# Bash 3.2 compatible; needs curl and jq. Secrets reach curl on stdin, never on a command line.
# shellcheck source-path=SCRIPTDIR

set -u -o pipefail
PROG=conformance
HERE=$(cd "$(dirname "$0")" && pwd) || exit 2
# shellcheck source=overlay-lib.sh
. "$HERE/overlay-lib.sh"

usage() { echo "usage: $0 [--env FILE]" >&2; exit 2; }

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

# jwt_payload TOKEN (used by the token level): prints the decoded payload JSON (URL-safe alphabet, padded, then @base64d).
# shellcheck disable=SC2317
jwt_payload() {
  printf '%s' "$1" | jq -Rr 'split(".")[1] | gsub("-"; "+") | gsub("_"; "/")
    | . + ("=" * ((4 - length % 4) % 4)) | @base64d'
}

# jq_ok JSON FILTER: exit 0 when the filter yields true for the JSON.
jq_ok() {
  printf '%s' "$1" | jq -e "$2" >/dev/null 2>&1
}

# client_scopes_of CLIENT_ID: prints the default client scope names of the client, one per line.
client_scopes_of() {
  local list id
  list=$(admin_get "/clients?clientId=$1") || return 1
  id=$(printf '%s' "$list" | jq -r '.[0].id // empty') || return 1
  [ -n "$id" ] || return 1
  admin_get "/clients/$id/default-client-scopes" | jq -r '.[].name'
}

# --- arguments and variables ------------------------------------------------------------------
ENV_FILE=""
while [ $# -gt 0 ]; do
  case $1 in
    --env) [ $# -ge 2 ] || usage; ENV_FILE=$2; shift 2 ;;
    *) usage ;;
  esac
done
if [ -z "$ENV_FILE" ] && [ -f ./overlay.env ]; then ENV_FILE=./overlay.env; fi
if [ -n "$ENV_FILE" ]; then
  load_overlay_env "$ENV_FILE"
else
  KC_ADMIN_REALM=${KC_ADMIN_REALM:-${KC_REALM:-}}
  ROLES=$(lower "${ROLES:-}")
fi
require_vars KC_URL KC_REALM SYSTEM_AUDIENCE ROLES GATEWAY_CLIENT_ID MOBILE_CLIENT_ID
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
if printf '%s' "$scopes" | jq -e --arg n "$AUD_SCOPE" --arg a "$SYSTEM_AUDIENCE" \
  'any(.[]; .name == $n and any(.protocolMappers[]?; .config["included.custom.audience"] == $a))' >/dev/null 2>&1; then
  check audience-scope 0 ""
else
  check audience-scope 1 "client scope $AUD_SCOPE is missing or its audience mapper does not include $SYSTEM_AUDIENCE"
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

if jq_ok "$realm" '.accessTokenLifespan <= 300'; then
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

printf 'conformance: %s passed, %s failed\n' "$PASSED" "$FAILED"
[ "$FAILED" -eq 0 ] || exit 1
exit 0
