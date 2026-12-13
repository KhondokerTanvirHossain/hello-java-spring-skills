#!/usr/bin/env bash
# Sets an existing Keycloak realm up for the auth contract, with Keycloak's own kcadm.sh.
#
# Idempotent: every object is looked up by name, and a second run prints "overlay: 0 changes".
# It merges and never replaces, and raises and never lowers. It ensures:
#   - the audience scope <SYSTEM_AUDIENCE>-audience: oidc-audience-mappers that put SYSTEM_AUDIENCE
#     and the gateway client into aud (Keycloak 26 introspects only for a client in the audience);
#   - basic, roles and the audience scope as realm default scopes;
#   - the realm roles in ROLES, compared regardless of case, created lower-case, never deleted;
#   - with AUDIT_CONSOLE_CLIENT_ID and AUDIT_CONSOLE_BASE_URL both set: the realm role auditor and the
#     audit console's client (confidential, standard flow, PKCE S256) with a mapper that puts the
#     realm roles into its ID token as realm_access.roles;
#   - the gateway and mobile clients, merged and never replaced: redirect URIs and default scopes are
#     added, only the security fields are enforced (each change is reported), nothing is removed;
#   - the realm's security settings, raised and never lowered: access token lifespan 300 s at most,
#     refresh tokens revoked on use, brute-force detection (turned on only when it is off) and a
#     password policy (set only when the realm has none).
# With TENANCY set (see "Tenancy" in README.md) it also ensures what a tenant needs: in a tenant realm
# (TENANCY=tenant-realm, realm <TENANT_REALM_PREFIX><TENANT_ID>) the client scope
# <SYSTEM_AUDIENCE>-tenant with a hardcoded tenant_id claim, a hardcoded tenant_mode=realm claim on
# the gateway, mobile, audit console and test clients, the gateway's per-tenant redirect URIs and the
# audit console's redirect URI <AUDIT_CONSOLE_BASE_URL>/login/oauth2/code/tenant-<TENANT_ID>; in a
# shared realm (TENANCY=shared-realm) organizations, the client scope organization with the tenant_id,
# tenant_mode and organization mappers, and that scope as an optional scope of the gateway, mobile and
# audit console clients. With REGISTRY_CONSOLE_CLIENT_ID and REGISTRY_CONSOLE_BASE_URL both set: the realm role
# platform-admin and the registry console's client, as for the audit console. With --api-client SLUG:
# the client api-SLUG (client credentials only) with its tenant claims and service-account roles.
# With --test-client (dev and staging only), it then ensures the conformance test client
# <SYSTEM_AUDIENCE>-conformance (confidential, direct grants through the realm's built-in
# "direct grant" flow) and the test user TEST_USERNAME, complete for the realm's User Profile.
#
# Usage: apply-overlay.sh [--env FILE] [--test-client | --remove-test-client] [--create-realm]
#                         [--api-client SLUG]
#   --env FILE              the system's overlay file (default ./overlay.env; see overlay.env.example)
#   --test-client           the whole overlay, then the test client and user; refused when
#                           ENVIRONMENT=prod in the file or the environment, or when the two differ
#   --remove-test-client    only deletes the test client and user (allowed in every environment)
#   --create-realm          TENANCY=tenant-realm only: creates the realm (enabled) when it is missing, then
#                           runs the overlay; the admin account must be one that may create realms
#   --api-client SLUG       the whole overlay, then the client api-SLUG (API_CLIENT_ROLES, API_CLIENT_AUTH,
#                           API_CLIENT_JWKS_URL); with a tenant realm SLUG must equal TENANT_ID
# A variable set in the environment wins over the file; each one that differs from the file prints
# "note: <KEY> from the environment overrides <file>" (never the value).
# Environment (never the file): KC_ADMIN_USER and KC_ADMIN_PASSWORD (a realm admin, signed in on
# KC_ADMIN_REALM); TEST_USER_PASSWORD (the test user's password, --test-client only; set when the
# user is created); KCADM (a local kcadm.sh, else the stock image runs through docker run);
# KC_DOCKER_NETWORK (the docker network that reaches KC_URL); KEYCLOAK_IMAGE (the image whose
# kcadm.sh runs, default quay.io/keycloak/keycloak:26.8.2).
# Output: one line per action (created, changed, added, removed, kept), the client-secret hint,
# then "overlay: <n> changes". Exit 0 done; 1 "FAIL overlay: <reason>" (server unreachable, realm
# missing, another system's audience scope, a failed kcadm call); 2 usage or a refused input.
#
# Bash 3.2 compatible; needs jq, and docker unless KCADM is set.
# shellcheck source-path=SCRIPTDIR

set -u -o pipefail
PROG=overlay
HERE=$(cd "$(dirname "$0")" && pwd) || exit 2
# shellcheck source=overlay-lib.sh
. "$HERE/overlay-lib.sh"

usage() { echo "usage: $0 [--env FILE] [--test-client | --remove-test-client] [--create-realm] [--api-client SLUG]" >&2; exit 2; }

# --- preflight 1: arguments ----------------------------------------------------------------
ENV_FILE=./overlay.env
MODE=apply
CREATE_REALM=0
API_SLUG=""
while [ $# -gt 0 ]; do
  case $1 in
    --env) [ $# -ge 2 ] || usage; ENV_FILE=$2; shift 2 ;;
    --test-client) [ "$MODE" = apply ] || usage; MODE=test-client; shift ;;
    --remove-test-client) [ "$MODE" = apply ] || usage; MODE=remove-test-client; shift ;;
    --create-realm) CREATE_REALM=1; shift ;;
    --api-client) [ $# -ge 2 ] || usage; API_SLUG=$2; shift 2 ;;
    *) usage ;;
  esac
done
if [ "$MODE" = remove-test-client ] && { [ "$CREATE_REALM" = 1 ] || [ -n "$API_SLUG" ]; }; then usage; fi

# --- preflight 2-4: the overlay file, the variables, their values ---------------------------
load_overlay_env "$ENV_FILE"
require_vars KC_URL KC_REALM SYSTEM_AUDIENCE ROLES GATEWAY_CLIENT_ID GATEWAY_BASE_URL \
  MOBILE_CLIENT_ID MOBILE_REDIRECT_URIS ENVIRONMENT
require_vars KC_ADMIN_USER KC_ADMIN_PASSWORD

case $ENVIRONMENT in
  dev | staging | prod) ;;
  *) die 2 "ENVIRONMENT must be dev, staging or prod, not '$ENVIRONMENT'" ;;
esac
printf '%s\n' "$SYSTEM_AUDIENCE" | LC_ALL=C grep -Eq '^[a-z][a-z0-9-]*$' \
  || die 2 "SYSTEM_AUDIENCE '$SYSTEM_AUDIENCE' must match ^[a-z][a-z0-9-]*\$"
for url_var in KC_URL GATEWAY_BASE_URL; do
  case ${!url_var} in
    http://?* | https://?*) printf -v "$url_var" '%s' "${!url_var%/}" ;;
    *) die 2 "$url_var must start with http:// or https://" ;;
  esac
done
case $KC_REALM in
  */* | *[[:space:]]*) die 2 "KC_REALM '$KC_REALM' is not a realm name" ;;
esac
[ -n "$(split_list "$ROLES")" ] || die 2 "ROLES holds no role"
audit_console_check
if [ "$AUDIT_CONSOLE" = 1 ]; then
  case $AUDIT_CONSOLE_CLIENT_ID in
    *[[:space:]]*) die 2 "AUDIT_CONSOLE_CLIENT_ID '$AUDIT_CONSOLE_CLIENT_ID' must not contain white space" ;;
    "$GATEWAY_CLIENT_ID" | "$MOBILE_CLIENT_ID" | "$SYSTEM_AUDIENCE-conformance")
      die 2 "AUDIT_CONSOLE_CLIENT_ID '$AUDIT_CONSOLE_CLIENT_ID' is the gateway, mobile or test client; the console needs its own client" ;;
  esac
  case $AUDIT_CONSOLE_BASE_URL in
    http://?* | https://?*) AUDIT_CONSOLE_BASE_URL=${AUDIT_CONSOLE_BASE_URL%/} ;;
    *) die 2 "AUDIT_CONSOLE_BASE_URL must start with http:// or https://" ;;
  esac
fi
registry_console_check
if [ "$REGISTRY_CONSOLE" = 1 ]; then
  case $REGISTRY_CONSOLE_CLIENT_ID in
    *[[:space:]]*) die 2 "REGISTRY_CONSOLE_CLIENT_ID '$REGISTRY_CONSOLE_CLIENT_ID' must not contain white space" ;;
    "$GATEWAY_CLIENT_ID" | "$MOBILE_CLIENT_ID" | "$SYSTEM_AUDIENCE-conformance")
      die 2 "REGISTRY_CONSOLE_CLIENT_ID '$REGISTRY_CONSOLE_CLIENT_ID' is the gateway, mobile or test client; the console needs its own client" ;;
  esac
  [ "$AUDIT_CONSOLE" = 0 ] || [ "$REGISTRY_CONSOLE_CLIENT_ID" != "$AUDIT_CONSOLE_CLIENT_ID" ] \
    || die 2 "REGISTRY_CONSOLE_CLIENT_ID is the audit console's client; each console needs its own client"
  case $REGISTRY_CONSOLE_BASE_URL in
    http://?* | https://?*) REGISTRY_CONSOLE_BASE_URL=${REGISTRY_CONSOLE_BASE_URL%/} ;;
    *) die 2 "REGISTRY_CONSOLE_BASE_URL must start with http:// or https://" ;;
  esac
fi

# Tenancy: the mode, the tenant realm's name and origins, and the API client's inputs.
if [ "$MODE" = remove-test-client ]; then tenancy_check 0; else tenancy_check 1; fi
[ "$CREATE_REALM" = 0 ] || [ "$TENANCY" = tenant-realm ] || die 2 "--create-realm needs TENANCY=tenant-realm"
API_CLIENT_AUTH=${API_CLIENT_AUTH:-client-secret}
API_ROLE_LIST=""
ROLE_SET=$(split_list "$ROLES" | tr '\n' ' ')
if [ -n "$API_SLUG" ]; then
  slug_ok "$API_SLUG" || die 2 "--api-client: '$API_SLUG' must match [a-z][a-z0-9-]{1,30}"
  [ "$TENANCY" != tenant-realm ] || [ "$API_SLUG" = "$TENANT_ID" ] \
    || die 2 "--api-client $API_SLUG must equal TENANT_ID ($TENANT_ID) with TENANCY=tenant-realm"
  [ -n "${API_CLIENT_ROLES:-}" ] || die 2 "API_CLIENT_ROLES is not set (--api-client needs it)"
  while IFS= read -r role; do
    role=$(lower "$role")
    case " $ROLE_SET" in
      *" $role "*) ;;
      *) die 2 "API_CLIENT_ROLES: '$role' is not one of ROLES" ;;
    esac
    API_ROLE_LIST="$API_ROLE_LIST$role"$'\n'
  done <<<"$(split_list "$API_CLIENT_ROLES")"
  [ -n "$API_ROLE_LIST" ] || die 2 "API_CLIENT_ROLES holds no role"
  case $API_CLIENT_AUTH in
    client-secret) ;;
    private-key-jwt)
      case ${API_CLIENT_JWKS_URL:-} in
        https://?*) ;;
        *) die 2 "API_CLIENT_JWKS_URL must start with https:// with API_CLIENT_AUTH=private-key-jwt" ;;
      esac ;;
    *) die 2 "API_CLIENT_AUTH must be client-secret or private-key-jwt, not '$API_CLIENT_AUTH'" ;;
  esac
fi

# --- preflight 5: the test client is never made in prod ---------------------------------------
# Refused when the file or the environment says prod, or when the two disagree.
[ "$MODE" != test-client ] || refuse_prod --test-client
[ "$MODE" != test-client ] || require_vars TEST_USER_PASSWORD
test_user_defaults

command -v jq >/dev/null 2>&1 || die 1 "jq is not installed"
if [ -z "${KCADM:-}" ]; then
  command -v docker >/dev/null 2>&1 || die 1 "docker is not installed (or set KCADM to a local kcadm.sh)"
fi

# The test user's attributes, {"key": ["value", ...]}, from TEST_USER_ATTRIBUTES (key=value,...).
TEST_ATTRS='{}'
if [ "$MODE" = test-client ]; then
  while IFS= read -r item; do
    [ -n "$item" ] || continue
    case $item in
      *=*) ;;
      *) die 2 "TEST_USER_ATTRIBUTES: '$item' is not key=value" ;;
    esac
    key=${item%%=*}
    value=${item#*=}
    trim_var key
    trim_var value
    [ -n "$key" ] || die 2 "TEST_USER_ATTRIBUTES: '$item' has no key"
    TEST_ATTRS=$(jq -c --arg k "$key" --arg v "$value" '.[$k] += [$v]' <<<"$TEST_ATTRS")
  done <<<"$(split_list "${TEST_USER_ATTRIBUTES:-}")"
fi

# --- kcadm ----------------------------------------------------------------------------------
# The kcadm config (the admin's tokens) lives in WORK, readable by this user only, removed on exit.
WORK=$(mktemp -d) || die 1 "cannot create a temporary directory"
chmod 700 "$WORK"
trap 'rm -rf "$WORK"' EXIT

kc() {
  if [ -n "${KCADM:-}" ]; then
    "$KCADM" "$@" --config "$WORK/kcadm.config"
  else
    docker run --rm -i --user "$(id -u):$(id -g)" ${KC_DOCKER_NETWORK:+--network "$KC_DOCKER_NETWORK"} \
      -e KC_CLI_PASSWORD -v "$WORK:/work" --entrypoint /opt/keycloak/bin/kcadm.sh \
      "${KEYCLOAK_IMAGE:-quay.io/keycloak/keycloak:26.8.2}" "$@" --config /work/kcadm.config
  fi
}

# kcadm's own error text, shown on stderr when a call fails.
show_kc_error() { sed 's/^/  kcadm: /' "$WORK/kc.err" >&2; }

# kc_call STEP ARGS...: runs kc with the caller's stdin (a here-string body, or /dev/null) and
# keeps its stdout in KC_OUT. A failure exits 1: "FAIL overlay: STEP: kcadm exited <code>".
# Never call it inside $(...): KC_OUT and the exit would stay in the subshell.
KC_OUT=""
kc_call() {
  local step=$1 rc
  shift
  KC_OUT=$(kc "$@" 2>"$WORK/kc.err")
  rc=$?
  if [ "$rc" -ne 0 ]; then
    show_kc_error
    die 1 "$step: kcadm exited $rc"
  fi
}

# --- reporting ------------------------------------------------------------------------------
# One line per action. Every one but kept counts as a change. Never call them inside $(...).
CHANGES=0
created() { printf 'created %s %s\n' "$1" "$2"; CHANGES=$((CHANGES + 1)); }
changed() { printf 'changed %s %s: %s %s -> %s\n' "$1" "$2" "$3" "$4" "$5"; CHANGES=$((CHANGES + 1)); }
added() { printf 'added %s %s: %s %s\n' "$1" "$2" "$3" "$4"; CHANGES=$((CHANGES + 1)); }
removed() { printf 'removed %s %s\n' "$1" "$2"; CHANGES=$((CHANGES + 1)); }
# kept KIND NAME WHAT REASON; an empty WHAT prints "kept KIND NAME (REASON)".
kept() {
  if [ -n "$3" ]; then
    printf 'kept %s %s: %s (%s)\n' "$1" "$2" "$3" "$4"
  else
    printf 'kept %s %s (%s)\n' "$1" "$2" "$4"
  fi
}

# --- client scopes --------------------------------------------------------------------------
AUDIENCE_SCOPE=$SYSTEM_AUDIENCE-audience
AUDIENCE_CONFIG=$(jq -cn --arg aud "$SYSTEM_AUDIENCE" '{
  "included.custom.audience": $aud,
  "access.token.claim": "true",
  "introspection.token.claim": "true",
  "id.token.claim": "false"
}')
AUDIENCE_MAPPER=$(jq -cn --argjson config "$AUDIENCE_CONFIG" \
  '{name: "audience", protocol: "openid-connect", protocolMapper: "oidc-audience-mapper", config: $config}')
# The gateway client in aud as well: Keycloak 26 answers introspection only for a client in the
# token's audience, and the gateway introspects every token of the system.
GATEWAY_AUDIENCE_CONFIG=$(jq -cn --arg client "$GATEWAY_CLIENT_ID" '{
  "included.client.audience": $client,
  "access.token.claim": "true",
  "introspection.token.claim": "true",
  "id.token.claim": "false"
}')
GATEWAY_AUDIENCE_MAPPER=$(jq -cn --argjson config "$GATEWAY_AUDIENCE_CONFIG" \
  '{name: "gateway-audience", protocol: "openid-connect", protocolMapper: "oidc-audience-mapper", config: $config}')

# The realm's client scopes, with their mappers; read once, again after a scope is created.
SCOPES_JSON="[]"
load_scopes() {
  kc_call "read client scopes" get client-scopes -r "$KC_REALM" </dev/null
  SCOPES_JSON=$KC_OUT
}

# scope_id NAME: the id of the client scope NAME (from SCOPES_JSON), empty if none.
scope_id() {
  jq -r --arg n "$1" 'first(.[] | select(.name == $n) | .id) // empty' <<<"$SCOPES_JSON"
}

ensure_audience_scope() {
  local id body
  id=$(scope_id "$AUDIENCE_SCOPE")
  if [ -z "$id" ]; then
    body=$(jq -cn --arg name "$AUDIENCE_SCOPE" --arg aud "$SYSTEM_AUDIENCE" \
      --argjson mapper "$AUDIENCE_MAPPER" --argjson gateway "$GATEWAY_AUDIENCE_MAPPER" \
      '{name: $name, protocol: "openid-connect", description: ("Puts " + $aud + " into the aud of access tokens and introspection"),
        protocolMappers: [$mapper, $gateway]}')
    kc_call "create client scope $AUDIENCE_SCOPE" create client-scopes -r "$KC_REALM" -f - <<<"$body"
    created client-scope "$AUDIENCE_SCOPE"
    load_scopes
    return 0
  fi
  ensure_audience_mapper "$id" included.custom.audience "$SYSTEM_AUDIENCE" "$AUDIENCE_MAPPER"
  ensure_audience_mapper "$id" included.client.audience "$GATEWAY_CLIENT_ID" "$GATEWAY_AUDIENCE_MAPPER"
}

# ensure_audience_mapper SCOPE_ID KEY VALUE MAPPER_JSON: our mapper is the audience mapper whose
# KEY is VALUE; a mapper for another audience stays. A missing one is added; a different config is
# laid over the stored one, and each changed key is reported.
ensure_audience_mapper() {
  local id=$1 match=$2 value=$3 want=$4 name config mapper diffs body key old new
  name=$(jq -r .name <<<"$want")
  config=$(jq -c .config <<<"$want")
  mapper=$(jq -c --arg id "$id" --arg k "$match" --arg v "$value" 'first(.[] | select(.id == $id) | .protocolMappers[]?
    | select(.protocolMapper == "oidc-audience-mapper" and .config[$k] == $v)) // empty' <<<"$SCOPES_JSON")
  if [ -z "$mapper" ]; then
    kc_call "add the $name mapper to $AUDIENCE_SCOPE" \
      create "client-scopes/$id/protocol-mappers/models" -r "$KC_REALM" -f - <<<"$want"
    added client-scope "$AUDIENCE_SCOPE" protocolMappers "$name"
    return 0
  fi
  diffs=$(jq -r --argjson want "$config" '.config as $have | $want | to_entries[]
    | select($have[.key] != .value) | [.key, ($have[.key] // "(none)"), .value] | @tsv' <<<"$mapper")
  [ -n "$diffs" ] || return 0
  # PUT needs the whole mapper: the stored one with our config keys laid over it.
  body=$(jq -c --argjson want "$config" '.config += $want' <<<"$mapper")
  kc_call "update the $name mapper of $AUDIENCE_SCOPE" \
    update "client-scopes/$id/protocol-mappers/models/$(jq -r .id <<<"$mapper")" -r "$KC_REALM" -f - <<<"$body"
  while IFS=$'\t' read -r key old new; do
    changed client-scope "$AUDIENCE_SCOPE" "$key" "$old" "$new"
  done <<<"$diffs"
}

# A scope the realm holds as optional is moved to default: Keycloak refuses it in both lists.
ensure_realm_default_scopes() {
  local have optional="" name id
  kc_call "read realm default scopes" get default-default-client-scopes -r "$KC_REALM" </dev/null
  have=$KC_OUT
  for name in basic roles "$AUDIENCE_SCOPE" ${TENANT_REALM_SCOPE:+"$TENANT_REALM_SCOPE"}; do
    jq -e --arg n "$name" 'any(.[]; .name == $n)' <<<"$have" >/dev/null && continue
    id=$(scope_id "$name")
    [ -n "$id" ] || die 1 "realm '$KC_REALM' has no client scope '$name'"
    if [ -z "$optional" ]; then
      kc_call "read realm optional scopes" get default-optional-client-scopes -r "$KC_REALM" </dev/null
      optional=$KC_OUT
    fi
    if jq -e --arg n "$name" 'any(.[]; .name == $n)' <<<"$optional" >/dev/null; then
      kc_call "remove $name from the realm optional scopes" \
        delete "default-optional-client-scopes/$id" -r "$KC_REALM" </dev/null
      kc_call "add $name as a realm default scope" \
        update "default-default-client-scopes/$id" -r "$KC_REALM" </dev/null
      changed realm "$KC_REALM" "scope $name" optional default
    else
      kc_call "add $name as a realm default scope" \
        update "default-default-client-scopes/$id" -r "$KC_REALM" </dev/null
      added realm "$KC_REALM" "default scope" "$name"
    fi
  done
}

# Roles are compared regardless of case; an existing role in another case is the realm's and stays.
ensure_roles() {
  local have role match body seen=" "
  kc_call "read realm roles" get roles -r "$KC_REALM" </dev/null
  have=$KC_OUT
  while IFS= read -r role <&3; do
    case $seen in *" $role "*) continue ;; esac
    seen="$seen$role "
    jq -e --arg r "$role" 'any(.[]; .name == $r)' <<<"$have" >/dev/null && continue
    match=$(jq -r --arg r "$role" 'first(.[] | .name | select(ascii_downcase == $r)) // empty' <<<"$have")
    if [ -n "$match" ]; then
      kept role "$match" "" "matches $role regardless of case"
      continue
    fi
    body=$(jq -cn --arg r "$role" '{name: $r}')
    kc_call "create role $role" create roles -r "$KC_REALM" -f - <<<"$body"
    created role "$role"
  done 3<<<"$(split_list "$ROLES"
    [ "$AUDIT_CONSOLE" = 0 ] || echo auditor
    [ "$REGISTRY_CONSOLE" = 0 ] || echo platform-admin
    { [ "$TENANCY" = shared-realm ] && [ "$AUDIT_CONSOLE" = 1 ]; } && echo platform-auditor
    true)"
}

# --- tenancy: scopes and mappers ----------------------------------------------------------------
# Every mapper this overlay adds for a tenant sets the access token, ID token and introspection claims:
# the gateway judges tenant claims from the introspection answer only.
TENANT_SCOPE=$SYSTEM_AUDIENCE-tenant
TENANT_REALM_SCOPE=""
[ "$TENANCY" != tenant-realm ] || TENANT_REALM_SCOPE=$TENANT_SCOPE
TENANT_MODE_REALM_MAPPER=""

# hardcoded_mapper NAME VALUE: a hardcoded claim mapper (a string claim NAME with the value VALUE).
hardcoded_mapper() {
  jq -cn --arg n "$1" --arg v "$2" '{name: $n, protocol: "openid-connect", protocolMapper: "oidc-hardcoded-claim-mapper",
    config: {"claim.name": $n, "claim.value": $v, "jsonType.label": "String",
      "access.token.claim": "true", "id.token.claim": "true", "introspection.token.claim": "true"}}'
}

# ensure_scope_mapper SCOPE MAPPER_JSON: the mapper of that name in the scope (read from SCOPES_JSON):
# added when missing; otherwise our config keys are laid over the stored ones, each change reported.
ensure_scope_mapper() {
  local scope=$1 want=$2 id name config mapper diffs body key old new
  id=$(scope_id "$scope")
  name=$(jq -r .name <<<"$want")
  config=$(jq -c .config <<<"$want")
  mapper=$(jq -c --arg id "$id" --arg n "$name" 'first(.[] | select(.id == $id) | .protocolMappers[]?
    | select(.name == $n)) // empty' <<<"$SCOPES_JSON")
  if [ -z "$mapper" ]; then
    kc_call "add the $name mapper to $scope" create "client-scopes/$id/protocol-mappers/models" -r "$KC_REALM" -f - <<<"$want"
    added client-scope "$scope" protocolMappers "$name"
    return 0
  fi
  diffs=$(jq -r --argjson want "$config" '.config as $have | $want | to_entries[]
    | select($have[.key] != .value) | [.key, ($have[.key] // "(none)"), .value] | @tsv' <<<"$mapper")
  [ -n "$diffs" ] || return 0
  body=$(jq -c --argjson want "$config" '.config += $want' <<<"$mapper")
  kc_call "update the $name mapper of $scope" \
    update "client-scopes/$id/protocol-mappers/models/$(jq -r .id <<<"$mapper")" -r "$KC_REALM" -f - <<<"$body"
  while IFS=$'\t' read -r key old new; do
    changed client-scope "$scope" "mapper $name $key" "$old" "$new"
  done <<<"$diffs"
}

# ensure_bare_scope NAME DESCRIPTION: creates the client scope when it is missing (no mappers).
ensure_bare_scope() {
  local body
  [ -z "$(scope_id "$1")" ] || return 0
  body=$(jq -cn --arg n "$1" --arg d "$2" '{name: $n, protocol: "openid-connect", description: $d}')
  kc_call "create client scope $1" create client-scopes -r "$KC_REALM" -f - <<<"$body"
  created client-scope "$1"
  load_scopes
}

# Tenant realm: the scope <SYSTEM_AUDIENCE>-tenant puts the tenant's slug into every token of the realm.
ensure_tenant_scope() {
  ensure_bare_scope "$TENANT_SCOPE" "Puts the tenant id of realm $KC_REALM into tokens and introspection"
  ensure_scope_mapper "$TENANT_SCOPE" "$(hardcoded_mapper tenant_id "$TENANT_ID")"
  load_scopes
}

# Shared realm: organizations on (raised, never lowered).
ensure_organizations() {
  kc_call "read realm $KC_REALM" get "realms/$KC_REALM" </dev/null
  jq -e '.organizationsEnabled == true' <<<"$KC_OUT" >/dev/null && return 0
  local old
  old=$(jq -r '.organizationsEnabled // false' <<<"$KC_OUT")
  kc_call "turn organizations on in realm $KC_REALM" update "realms/$KC_REALM" -f - <<<'{"organizationsEnabled": true}'
  changed realm "$KC_REALM" organizationsEnabled "$old" true
}

# Shared realm: the scope organization carries the tenant claims. Requested as organization:<alias>
# (or organization:*), it is an optional scope, so a token without it has none of these claims.
ensure_organization_scope() {
  local m
  ensure_bare_scope organization "Organization membership: tenant_id, tenant_mode and organization claims"
  m=$(jq -cn '{name: "tenant_id", protocol: "openid-connect", protocolMapper: "oidc-organization-membership-mapper",
    config: {"claim.name": "tenant_id", "jsonType.label": "String", "multivalued": "false",
      "access.token.claim": "true", "id.token.claim": "true", "introspection.token.claim": "true"}}')
  ensure_scope_mapper organization "$m"
  ensure_scope_mapper organization "$(hardcoded_mapper tenant_mode organization)"
  m=$(jq -cn '{name: "organization", protocol: "openid-connect", protocolMapper: "oidc-organization-membership-mapper",
    config: {"claim.name": "organization", "jsonType.label": "String", "multivalued": "true", "addOrganizationId": "true",
      "access.token.claim": "true", "id.token.claim": "true", "introspection.token.claim": "true"}}')
  ensure_scope_mapper organization "$m"
  load_scopes
}

# ensure_client_mappers UUID CLIENT_ID MAPPERS_JSON: MAPPERS_JSON is a list of client mappers. Each
# missing one is added; of an existing one (by name) our config keys are laid over the stored ones.
ensure_client_mappers() {
  local uuid=$1 cid=$2 wanted=$3 have want name config mapper diffs body key old new
  kc_call "read mappers of client $cid" get "clients/$uuid/protocol-mappers/models" -r "$KC_REALM" </dev/null
  have=$KC_OUT
  while IFS= read -r want <&3; do
    [ -n "$want" ] || continue
    name=$(jq -r .name <<<"$want")
    config=$(jq -c .config <<<"$want")
    mapper=$(jq -c --arg n "$name" 'first(.[] | select(.name == $n)) // empty' <<<"$have")
    if [ -z "$mapper" ]; then
      kc_call "add the $name mapper to $cid" create "clients/$uuid/protocol-mappers/models" -r "$KC_REALM" -f - <<<"$want"
      added client "$cid" protocolMappers "$name"
      continue
    fi
    diffs=$(jq -r --argjson want "$config" '.config as $have | $want | to_entries[]
      | select($have[.key] != .value) | [.key, ($have[.key] // "(none)"), .value] | @tsv' <<<"$mapper")
    [ -n "$diffs" ] || continue
    body=$(jq -c --argjson want "$config" '.config += $want' <<<"$mapper")
    kc_call "update the $name mapper of $cid" \
      update "clients/$uuid/protocol-mappers/models/$(jq -r .id <<<"$mapper")" -r "$KC_REALM" -f - <<<"$body"
    while IFS=$'\t' read -r key old new; do
      changed client "$cid" "mapper $name $key" "$old" "$new"
    done <<<"$diffs"
  done 3<<<"$(jq -c '.[]' <<<"$wanted")"
}

# ensure_client_optional_scope UUID CLIENT_ID SCOPE: the scope is an optional (or already a default)
# scope of the client; added as optional when it is neither. Nothing is removed.
ensure_client_optional_scope() {
  local uuid=$1 cid=$2 name=$3 id list
  for list in optional default; do
    kc_call "read $list scopes of client $cid" get "clients/$uuid/$list-client-scopes" -r "$KC_REALM" </dev/null
    ! jq -e --arg n "$name" 'any(.[]; .name == $n)' <<<"$KC_OUT" >/dev/null || return 0
  done
  id=$(scope_id "$name")
  [ -n "$id" ] || die 1 "realm '$KC_REALM' has no client scope '$name'"
  kc_call "add $name as an optional scope of client $cid" \
    update "clients/$uuid/optional-client-scopes/$id" -r "$KC_REALM" </dev/null
  added client "$cid" "optional scope" "$name"
}

# tenancy_client_extras UUID CLIENT_ID [organization]: what TENANCY adds to a client the overlay manages.
# Tenant realm: the tenant scope as a default scope and a hardcoded tenant_mode=realm mapper.
# Shared realm, with "organization": the organization scope as an optional scope.
tenancy_client_extras() {
  case $TENANCY in
    tenant-realm)
      ensure_client_default_scopes "$1" "$2" "$TENANT_SCOPE"
      ensure_client_mappers "$1" "$2" "[$(hardcoded_mapper tenant_mode realm)]"
      ;;
    shared-realm)
      [ "${3:-}" != organization ] || ensure_client_optional_scope "$1" "$2" organization
      ;;
  esac
}

# --- clients --------------------------------------------------------------------------------
# client_uuid CLIENT_ID: looks the client up by clientId (one kcadm call) and sets CLIENT_UUID (empty
# when there is none) and CLIENT_JSON (its stored representation, empty when there is none). It
# prints nothing, so call it directly, never inside $(...).
CLIENT_UUID=""
CLIENT_JSON=""
client_uuid() {
  kc_call "read client $1" get clients -r "$KC_REALM" -q "clientId=$1" </dev/null
  CLIENT_JSON=$(jq -c 'first(.[]) // empty' <<<"$KC_OUT")
  CLIENT_UUID=""
  [ -z "$CLIENT_JSON" ] || CLIENT_UUID=$(jq -r .id <<<"$CLIENT_JSON")
}

# ensure_client_default_scopes CLIENT_UUID CLIENT_ID SCOPE_NAME...: adds each scope the client
# lacks as a default scope; one read, one call per missing scope. Nothing is removed.
ensure_client_default_scopes() {
  local uuid=$1 cid=$2 have name id
  shift 2
  kc_call "read default scopes of client $cid" get "clients/$uuid/default-client-scopes" -r "$KC_REALM" </dev/null
  have=$KC_OUT
  for name in "$@"; do
    jq -e --arg n "$name" 'any(.[]; .name == $n)' <<<"$have" >/dev/null && continue
    id=$(scope_id "$name")
    [ -n "$id" ] || die 1 "realm '$KC_REALM' has no client scope '$name'"
    kc_call "add $name as a default scope of client $cid" \
      update "clients/$uuid/default-client-scopes/$id" -r "$KC_REALM" </dev/null
    added client "$cid" "default scope" "$name"
  done
}

# The merge plan for an existing client, as one JSON object: {changes: [[field, old, new]],
# uris: [uri], post: [uri], body: {...}}. body holds only what changes: the enforced flags, the whole
# attributes map (the stored one with ours laid over it) and the whole redirectUris list. A flag
# whose value is an object (authenticationFlowBindingOverrides) is laid over the stored object too.
# shellcheck disable=SC2016 # a jq program: its $variables are jq's
MERGE_PLAN='
  . as $c
  | ($d | del(.attributes)
     | with_entries(if (.value | type) == "object" then .value = (($c[.key] // {}) + .value) else . end)) as $flags
  | ($c.attributes // {}) as $have_attrs
  | [$flags | to_entries[] | select($c[.key] != .value)] as $flag_diffs
  | [($d.attributes // {}) | to_entries[] | select($have_attrs[.key] != .value)] as $attr_diffs
  | ($c.redirectUris // []) as $have_uris
  | [$uris[] | select(. as $u | $have_uris | index($u) | not)] as $new_uris
  | ($have_attrs["post.logout.redirect.uris"] // "" | split("##") | map(select(length > 0))) as $have_post
  | [$post[] | select(. as $u | $have_post | index($u) | not)] as $new_post
  | {
      changes: ([$flag_diffs[] | [.key, ($c[.key] | if . == null then "(none)" else tostring end), (.value | tostring)]]
        + [$attr_diffs[] | ["attributes.\"" + .key + "\"", ($have_attrs[.key] // "(none)"), .value]]),
      uris: $new_uris,
      post: $new_post,
      body: (
        ([$flag_diffs[] | {key, value}] | from_entries)
        + (if ($attr_diffs | length) + ($new_post | length) > 0
           then {attributes: ($have_attrs + ([$attr_diffs[] | {key, value}] | from_entries)
             + (if ($new_post | length) > 0 then {"post.logout.redirect.uris": (($have_post + $new_post) | join("##"))} else {} end))}
           else {} end)
        + (if ($new_uris | length) > 0 then {redirectUris: ($have_uris + $new_uris)} else {} end)
      )
    }'

# merge_client CLIENT_ID DESIRED_JSON URIS_JSON POST_LOGOUT_JSON [CREATE_ONLY_JSON]: DESIRED_JSON holds the enforced
# security fields (the flags and the PKCE attribute). A missing client is created in full. An
# existing one is merged: each differing enforced field is reported and set, each missing redirect
# and post-logout URI is added, and nothing else (web origins, back-channel logout, custom
# attributes) is sent. CREATE_ONLY_JSON (default {}) is laid over a new client only, such as
# webOrigins [] (Keycloak otherwise derives web origins from the redirect URIs). Leaves CLIENT_UUID set.
merge_client() {
  local cid=$1 desired=$2 uris=$3 post=$4 extra=${5:-\{\}} body plan field old new uri
  client_uuid "$cid"
  if [ -z "$CLIENT_UUID" ]; then
    body=$(jq -cn --arg id "$cid" --argjson d "$desired" --argjson uris "$uris" --argjson post "$post" --argjson extra "$extra" '
      $d + $extra + {clientId: $id, protocol: "openid-connect", enabled: true, redirectUris: $uris}
      | if ($post | length) > 0 then .attributes["post.logout.redirect.uris"] = ($post | join("##")) else . end')
    kc_call "create client $cid" create clients -r "$KC_REALM" -f - -i <<<"$body"
    CLIENT_UUID=$KC_OUT
    created client "$cid"
    return 0
  fi
  plan=$(jq -c --argjson d "$desired" --argjson uris "$uris" --argjson post "$post" "$MERGE_PLAN" <<<"$CLIENT_JSON")
  while IFS=$'\t' read -r field old new; do
    [ -z "$field" ] || changed client "$cid" "$field" "$old" "$new"
  done <<<"$(jq -r '.changes[] | @tsv' <<<"$plan")"
  while IFS= read -r uri; do
    [ -z "$uri" ] || added client "$cid" redirectUris "$uri"
  done <<<"$(jq -r '.uris[]' <<<"$plan")"
  while IFS= read -r uri; do
    [ -z "$uri" ] || added client "$cid" post.logout.redirect.uris "$uri"
  done <<<"$(jq -r '.post[]' <<<"$plan")"
  body=$(jq -c .body <<<"$plan")
  [ "$body" = "{}" ] && return 0
  kc_call "update client $cid" update "clients/$CLIENT_UUID" -r "$KC_REALM" -f - <<<"$body"
}

# ensure_client_web_origins CLIENT_ID ORIGINS_JSON: each origin the client lacks is added to its web
# origins; nothing is removed. Sets CLIENT_UUID.
ensure_client_web_origins() {
  local cid=$1 origins=$2 new origin body
  client_uuid "$cid"
  new=$(jq -r --argjson want "$origins" '(.webOrigins // []) as $have | $want[] | select(. as $o | $have | index($o) | not)' <<<"$CLIENT_JSON")
  [ -n "$new" ] || return 0
  body=$(jq -c --argjson want "$origins" '{webOrigins: ((.webOrigins // []) as $h
    | $h + [$want[] | select(. as $o | $h | index($o) | not)])}' <<<"$CLIENT_JSON")
  kc_call "add web origins to client $cid" update "clients/$CLIENT_UUID" -r "$KC_REALM" -f - <<<"$body"
  while IFS= read -r origin; do
    added client "$cid" webOrigins "$origin"
  done <<<"$new"
}

GATEWAY_UUID=""
ensure_gateway_client() {
  local desired uris post origins
  desired='{"publicClient": false, "standardFlowEnabled": true, "directAccessGrantsEnabled": false,
    "implicitFlowEnabled": false, "serviceAccountsEnabled": false,
    "attributes": {"pkce.code.challenge.method": "S256"}}'
  if [ "$TENANCY" = tenant-realm ]; then
    # One redirect URI, post-logout URI and web origin per gateway origin; added, never removed.
    origins=$(printf '%s' "$GATEWAY_ORIGIN_LIST" | jq -R . | jq -cs .)
    uris=$(jq -c --arg t "$TENANT_ID" 'map(. + "/login/oauth2/code/tenant-" + $t)' <<<"$origins")
    post=$(jq -c 'map(. + "/")' <<<"$origins")
    merge_client "$GATEWAY_CLIENT_ID" "$desired" "$uris" "$post" "$(jq -cn --argjson o "$origins" '{webOrigins: $o}')"
    ensure_client_web_origins "$GATEWAY_CLIENT_ID" "$origins"
  else
    uris=$(jq -cn --arg u "$GATEWAY_BASE_URL/login/oauth2/code/keycloak" '[$u]')
    post=$(jq -cn --arg u "$GATEWAY_BASE_URL/" '[$u]')
    merge_client "$GATEWAY_CLIENT_ID" "$desired" "$uris" "$post"
  fi
  GATEWAY_UUID=$CLIENT_UUID
  ensure_client_default_scopes "$CLIENT_UUID" "$GATEWAY_CLIENT_ID" "$AUDIENCE_SCOPE" basic roles
  tenancy_client_extras "$CLIENT_UUID" "$GATEWAY_CLIENT_ID" organization
}

ensure_mobile_client() {
  local desired uris
  desired='{"publicClient": true, "standardFlowEnabled": true, "directAccessGrantsEnabled": false,
    "implicitFlowEnabled": false, "serviceAccountsEnabled": false,
    "attributes": {"pkce.code.challenge.method": "S256"}}'
  uris=$(split_list "$MOBILE_REDIRECT_URIS" | jq -R . | jq -cs .)
  merge_client "$MOBILE_CLIENT_ID" "$desired" "$uris" '[]'
  ensure_client_default_scopes "$CLIENT_UUID" "$MOBILE_CLIENT_ID" "$AUDIENCE_SCOPE" basic roles
  tenancy_client_extras "$CLIENT_UUID" "$MOBILE_CLIENT_ID" organization
}

# A console: a confidential client for a service's own console, no direct grants, and a mapper that
# puts the realm roles into the ID token, where the console reads them.
#   ensure_console_client ID BASE_URL ROLE   sets CONSOLE_UUID
# ROLE is the realm role the console is for. The audit console (auditor) has no audience scope: its
# tokens reach no service. Any other console (the registry's platform-admin) calls its own service's
# API with its user's token, so it gets the audience scope and its aud holds SYSTEM_AUDIENCE.
CONSOLE_UUID=""
CONSOLE_MAPPER_NAME="realm roles in ID token"
CONSOLE_MAPPER_CONFIG='{"claim.name": "realm_access.roles", "multivalued": "true", "id.token.claim": "true",
  "access.token.claim": "true", "userinfo.token.claim": "true", "jsonType.label": "String"}'
ensure_console_client() {
  local cid=$1 base=$2 role=$3 desired uris post mapper body diffs key old new sid list
  desired='{"publicClient": false, "standardFlowEnabled": true, "directAccessGrantsEnabled": false,
    "implicitFlowEnabled": false, "serviceAccountsEnabled": false,
    "attributes": {"pkce.code.challenge.method": "S256"}}'
  uris=$(jq -cn --arg u "$base/login/oauth2/code/keycloak" '[$u]')
  # In a tenant realm the audit console signs the tenant's auditors in through its registration tenant-<TENANT_ID>.
  # Added, never removed: a re-run puts it into a tenant realm made before the overlay set it.
  if [ "$role" = auditor ] && [ "$TENANCY" = tenant-realm ]; then
    uris=$(jq -cn --arg u "$base/login/oauth2/code/tenant-$TENANT_ID" '[$u]')
  fi
  post=$(jq -cn --arg u "$base/" '[$u]')
  # The registry console (any role but auditor) signs out to {baseUrl}/tenants, its own start page.
  if [ "$role" != auditor ]; then
    post=$(jq -cn --arg u "$base/" --arg t "$base/tenants" '[$u, $t]')
  fi
  merge_client "$cid" "$desired" "$uris" "$post" '{"webOrigins": []}'
  CONSOLE_UUID=$CLIENT_UUID
  if [ "$role" = auditor ]; then
    # A new client inherits the realm's default scopes, so the audience scope is taken off again (this
    # repairs an adopted client too).
    sid=$(scope_id "$AUDIENCE_SCOPE")
    for list in default optional; do
      kc_call "read $list scopes of client $cid" get "clients/$CONSOLE_UUID/$list-client-scopes" -r "$KC_REALM" </dev/null
      if jq -e --arg n "$AUDIENCE_SCOPE" 'any(.[]; .name == $n)' <<<"$KC_OUT" >/dev/null; then
        kc_call "remove $AUDIENCE_SCOPE from client $cid" \
          delete "clients/$CONSOLE_UUID/$list-client-scopes/$sid" -r "$KC_REALM" </dev/null
        removed client "$cid $list scope $AUDIENCE_SCOPE"
      fi
    done
  else
    ensure_client_default_scopes "$CONSOLE_UUID" "$cid" "$AUDIENCE_SCOPE" basic roles
  fi
  client_uuid "$cid"
  mapper=$(jq -c --arg n "$CONSOLE_MAPPER_NAME" 'first(.protocolMappers[]? | select(.name == $n)) // empty' <<<"$CLIENT_JSON")
  if [ -z "$mapper" ]; then
    body=$(jq -cn --arg n "$CONSOLE_MAPPER_NAME" --argjson c "$CONSOLE_MAPPER_CONFIG" \
      '{name: $n, protocol: "openid-connect", protocolMapper: "oidc-usermodel-realm-role-mapper", config: $c}')
    kc_call "add the $CONSOLE_MAPPER_NAME mapper to $cid" \
      create "clients/$CONSOLE_UUID/protocol-mappers/models" -r "$KC_REALM" -f - <<<"$body"
    added client "$cid" protocolMappers "$CONSOLE_MAPPER_NAME"
    return 0
  fi
  diffs=$(jq -r --argjson want "$CONSOLE_MAPPER_CONFIG" '.config as $have | $want | to_entries[]
    | select($have[.key] != .value) | [.key, ($have[.key] // "(none)"), .value] | @tsv' <<<"$mapper")
  [ -n "$diffs" ] || return 0
  body=$(jq -c --argjson want "$CONSOLE_MAPPER_CONFIG" '.config += $want' <<<"$mapper")
  kc_call "update the $CONSOLE_MAPPER_NAME mapper of $cid" \
    update "clients/$CONSOLE_UUID/protocol-mappers/models/$(jq -r .id <<<"$mapper")" -r "$KC_REALM" -f - <<<"$body"
  while IFS=$'\t' read -r key old new; do
    changed client "$cid" "mapper $CONSOLE_MAPPER_NAME $key" "$old" "$new"
  done <<<"$diffs"
}

# The API client api-<SLUG>: client credentials only (no flow, no direct grants), with the audience scope,
# the tenant claims as client mappers and the service account's realm roles API_CLIENT_ROLES (added, never
# removed). Its secret (or, with private-key-jwt, its JWKS URL) is never printed.
API_UUID=""
ensure_api_client() {
  local cid=api-$API_SLUG desired auth sa sa_id sa_name have role match
  auth=client-secret
  [ "$API_CLIENT_AUTH" != private-key-jwt ] || auth=client-jwt
  desired=$(jq -cn --arg a "$auth" --arg url "${API_CLIENT_JWKS_URL:-}" '{publicClient: false, standardFlowEnabled: false,
    directAccessGrantsEnabled: false, implicitFlowEnabled: false, serviceAccountsEnabled: true, clientAuthenticatorType: $a,
    attributes: (if $a == "client-jwt" then {"use.jwks.url": "true", "jwks.url": $url} else {} end)}')
  merge_client "$cid" "$desired" '[]' '[]'
  API_UUID=$CLIENT_UUID
  ensure_client_default_scopes "$API_UUID" "$cid" "$AUDIENCE_SCOPE" basic roles
  ensure_client_mappers "$API_UUID" "$cid" "[$(hardcoded_mapper tenant_id "$API_SLUG"), $(hardcoded_mapper tenant_mode api-client)]"
  kc_call "read the service account of client $cid" get "clients/$API_UUID/service-account-user" -r "$KC_REALM" </dev/null
  sa=$KC_OUT
  sa_id=$(jq -r .id <<<"$sa")
  sa_name=$(jq -r .username <<<"$sa")
  kc_call "read realm roles" get roles -r "$KC_REALM" </dev/null
  have=$KC_OUT
  kc_call "read realm roles of $sa_name" get "users/$sa_id/role-mappings/realm" -r "$KC_REALM" </dev/null
  while IFS= read -r role <&3; do
    [ -n "$role" ] || continue
    # The role as the realm spells it (roles are compared regardless of case).
    match=$(jq -r --arg r "$role" 'first(.[] | .name | select(ascii_downcase == $r)) // empty' <<<"$have")
    [ -n "$match" ] || die 1 "realm '$KC_REALM' has no role '$role' (API_CLIENT_ROLES)"
    jq -e --arg r "$match" 'any(.[]; .name == $r)' <<<"$KC_OUT" >/dev/null && continue
    kc_call "add role $match to $sa_name" add-roles -r "$KC_REALM" --uusername "$sa_name" --rolename "$match" </dev/null
    added user "$sa_name" "realm role" "$match"
  done 3<<<"$API_ROLE_LIST"
}

# --- the test client and user (--test-client, --remove-test-client) ----------------------------
# The test client is ours: confidential, direct grants on, standard flow off, and its direct grants
# go through the realm's built-in "direct grant" flow, whatever flow the realm binds. The realm's
# own flow bindings are never read or written.
ensure_test_client() {
  local flow desired
  kc_call "read authentication flows" get authentication/flows -r "$KC_REALM" </dev/null
  flow=$(jq -r 'first(.[] | select(.alias == "direct grant" and .builtIn) | .id) // empty' <<<"$KC_OUT")
  [ -n "$flow" ] || die 1 "realm '$KC_REALM' has no built-in flow 'direct grant'"
  desired=$(jq -cn --arg flow "$flow" '{publicClient: false, standardFlowEnabled: false,
    directAccessGrantsEnabled: true, authenticationFlowBindingOverrides: {direct_grant: $flow}}')
  merge_client "$TEST_CLIENT_ID" "$desired" '[]' '[]'
  ensure_client_default_scopes "$CLIENT_UUID" "$TEST_CLIENT_ID" "$AUDIENCE_SCOPE" basic roles
  tenancy_client_extras "$CLIENT_UUID" "$TEST_CLIENT_ID" organization
}

# USER_ID and USER_JSON: the test user (empty when there is none); set by test_user_lookup, which
# prints nothing, so call it directly, never inside $(...).
USER_ID=""
USER_JSON=""
test_user_lookup() {
  kc_call "read user $TEST_USERNAME" get users -r "$KC_REALM" -q "username=$TEST_USERNAME" -q exact=true </dev/null
  USER_JSON=$(jq -c 'first(.[]) // empty' <<<"$KC_OUT")
  USER_ID=""
  [ -z "$USER_JSON" ] || USER_ID=$(jq -r .id <<<"$USER_JSON")
}

# The fields enforced on an existing test user, from the stored user ($u) and ours ($attrs): lines
# (field, old, new) and the body, the stored user with ours laid over it (only when a line exists).
# shellcheck disable=SC2016 # a jq program: its $variables are jq's
USER_PLAN='
  def show: if . == null then "(none)" elif type == "array" then (if length == 0 then "[]" else join(",") end)
    else tostring end;
  . as $u
  | ($u.attributes // {}) as $have
  | ([{enabled: true, emailVerified: true, requiredActions: []} | to_entries[] | select($u[.key] != .value)
      | [.key, ($u[.key] | show), (.value | show)]]
     + [$attrs | to_entries[] | select($have[.key] != .value)
      | ["attributes." + .key, ($have[.key] | show), (.value | show)]]) as $changes
  | {changes: $changes,
     body: (if ($changes | length) > 0
            then $u + {enabled: true, emailVerified: true, requiredActions: [], attributes: ($have + $attrs)}
            else {} end)}'

# Sets the password of the user this run just created (USER_ID). Later runs never set it, so when
# Keycloak refuses it (most often the realm's password policy), the user is deleted again before
# the run fails: the next run then creates it afresh instead of keeping a user without a password.
set_new_user_password() {
  local rc
  KC_OUT=$(kc update "users/$USER_ID/reset-password" -r "$KC_REALM" -f - 2>"$WORK/kc.err" \
    < <(jq -cn '{type: "password", value: env.TEST_USER_PASSWORD, temporary: false}'))
  rc=$?
  [ "$rc" -eq 0 ] && return 0
  show_kc_error
  if kc delete "users/$USER_ID" -r "$KC_REALM" </dev/null >/dev/null 2>"$WORK/kc.err"; then
    die 1 "set the password of user $TEST_USERNAME: kcadm exited $rc (does TEST_USER_PASSWORD meet the realm's password policy?); the user was deleted again"
  fi
  show_kc_error
  die 1 "set the password of user $TEST_USERNAME: kcadm exited $rc, and deleting the user failed too; remove it with --remove-test-client"
}

# The test user, complete for the realm's User Profile. The password is set on creation only: it
# cannot be read back. It reaches kcadm as a JSON body on stdin, built by jq from the environment.
ensure_test_user() {
  local body plan field old new roles role
  test_user_lookup
  if [ -z "$USER_ID" ]; then
    body=$(jq -cn --arg u "$TEST_USERNAME" --arg email "$TEST_USERNAME@$SYSTEM_AUDIENCE.invalid" \
      --argjson attrs "$TEST_ATTRS" '{username: $u, enabled: true, firstName: "Conformance", lastName: "Check",
        email: $email, emailVerified: true, requiredActions: [], attributes: $attrs}')
    kc_call "create user $TEST_USERNAME" create users -r "$KC_REALM" -f - -i <<<"$body"
    USER_ID=$KC_OUT
    set_new_user_password
    created user "$TEST_USERNAME"
  else
    plan=$(jq -c --argjson attrs "$TEST_ATTRS" "$USER_PLAN" <<<"$USER_JSON")
    while IFS=$'\t' read -r field old new; do
      [ -z "$field" ] || changed user "$TEST_USERNAME" "$field" "$old" "$new"
    done <<<"$(jq -r '.changes[] | @tsv' <<<"$plan")"
    body=$(jq -c .body <<<"$plan")
    if [ "$body" != "{}" ]; then
      kc_call "update user $TEST_USERNAME" update "users/$USER_ID" -r "$KC_REALM" -f - <<<"$body"
    fi
  fi
  # The role as the realm spells it: roles are compared regardless of case, as in ensure_roles.
  kc_call "read realm roles" get roles -r "$KC_REALM" </dev/null
  role=$(jq -r --arg r "$TEST_ROLE" 'first(.[] | .name | select(ascii_downcase == $r)) // empty' <<<"$KC_OUT")
  [ -n "$role" ] || die 1 "realm '$KC_REALM' has no role '$TEST_ROLE' (TEST_ROLE)"
  kc_call "read realm roles of user $TEST_USERNAME" get "users/$USER_ID/role-mappings/realm" -r "$KC_REALM" </dev/null
  roles=$KC_OUT
  jq -e --arg r "$role" 'any(.[]; .name == $r)' <<<"$roles" >/dev/null && return 0
  kc_call "add role $role to user $TEST_USERNAME" \
    add-roles -r "$KC_REALM" --uusername "$TEST_USERNAME" --rolename "$role" </dev/null
  added user "$TEST_USERNAME" "realm role" "$role"
}

# Deletes only the test client and the test user, each when it exists.
remove_test_client() {
  client_uuid "$TEST_CLIENT_ID"
  if [ -n "$CLIENT_UUID" ]; then
    kc_call "delete client $TEST_CLIENT_ID" delete "clients/$CLIENT_UUID" -r "$KC_REALM" </dev/null
    removed client "$TEST_CLIENT_ID"
  fi
  test_user_lookup
  if [ -n "$USER_ID" ]; then
    kc_call "delete user $TEST_USERNAME" delete "users/$USER_ID" -r "$KC_REALM" </dev/null
    removed user "$TEST_USERNAME"
  fi
}

# --- realm security -------------------------------------------------------------------------
# Raised, never lowered. From one read of the realm, a jq program plans: lines (changed: field, old,
# new; kept: what, reason) and the body, which holds only the fields whose stored value differs from
# the one the overlay sets. Nothing the realm already sets more strictly is touched.
# shellcheck disable=SC2016 # a jq program: its $variables are jq's
SECURITY_PLAN='
  def show: if . == null then "(none)" else tostring end;
  . as $r
  | ($r.accessTokenLifespan // 300) as $life
  | ($r.passwordPolicy // "") as $policy
  | [
      (if $life > 300 then {change: ["accessTokenLifespan", ($life | show), "300"], set: {accessTokenLifespan: 300}}
       elif $life < 300 then {keep: ["accessTokenLifespan " + ($life | show), "stricter than 300"]}
       else empty end),
      ({revokeRefreshToken: true, refreshTokenMaxReuse: 0} | to_entries[] | select($r[.key] != .value)
        | {change: [.key, ($r[.key] | show), (.value | show)], set: {(.key): .value}}),
      (if $r.bruteForceProtected == true
       then {keep: ["brute-force detection", "as the realm sets it: failureFactor " + ($r.failureFactor | show)
         + ", waitIncrementSeconds " + ($r.waitIncrementSeconds | show)
         + ", maxFailureWaitSeconds " + ($r.maxFailureWaitSeconds | show)]}
       else ({bruteForceProtected: true, permanentLockout: false, failureFactor: 5,
              waitIncrementSeconds: 60, maxFailureWaitSeconds: 900} | to_entries[] | select($r[.key] != .value)
         | {change: [.key, ($r[.key] | show), (.value | show)], set: {(.key): .value}})
       end),
      (if $policy == ""
       then {change: ["passwordPolicy", "(none)", $want_policy], set: {passwordPolicy: $want_policy}}
       else {keep: ["passwordPolicy " + $policy, $own]}
       end)
    ] as $items
  | {changes: [$items[] | select(.change) | .change], kept: [$items[] | select(.keep) | .keep],
     body: ([$items[] | select(.set) | .set] | add // {})}'

ensure_realm_security() {
  local plan body field old new what reason
  kc_call "read realm $KC_REALM" get "realms/$KC_REALM" </dev/null
  plan=$(jq -c --arg want_policy "length(12) and notUsername and notEmail and passwordHistory(3)" \
    --arg own "the realm's own" \
    "$SECURITY_PLAN" <<<"$KC_OUT") || die 1 "read realm $KC_REALM: unexpected answer"
  while IFS=$'\t' read -r field old new; do
    [ -z "$field" ] || changed realm "$KC_REALM" "$field" "$old" "$new"
  done <<<"$(jq -r '.changes[] | @tsv' <<<"$plan")"
  while IFS=$'\t' read -r what reason; do
    [ -z "$what" ] || kept realm "$KC_REALM" "$what" "$reason"
  done <<<"$(jq -r '.kept[] | @tsv' <<<"$plan")"
  body=$(jq -c .body <<<"$plan")
  [ "$body" = "{}" ] && return 0
  kc_call "update realm $KC_REALM security settings" update "realms/$KC_REALM" -f - <<<"$body"
}

# --- preflight 6: sign in -------------------------------------------------------------------
# The password reaches kcadm only through KC_CLI_PASSWORD, for this one call.
export KC_CLI_PASSWORD="$KC_ADMIN_PASSWORD"
kc config credentials --server "$KC_URL" --realm "$KC_ADMIN_REALM" --user "$KC_ADMIN_USER" \
  </dev/null >/dev/null 2>"$WORK/kc.err"
rc=$?
unset KC_CLI_PASSWORD
if [ "$rc" -ne 0 ]; then
  show_kc_error
  die 1 "cannot sign in to $KC_URL (admin realm $KC_ADMIN_REALM)"
fi

# --- preflight 7: the realm exists ----------------------------------------------------------
kc get "realms/$KC_REALM" </dev/null >/dev/null 2>"$WORK/kc.err"
rc=$?
if [ "$rc" -ne 0 ]; then
  if grep -qi 'not found' "$WORK/kc.err" && [ "$CREATE_REALM" = 1 ] && [ "$MODE" != remove-test-client ]; then
    # --create-realm (tenant realm only): the realm is made enabled, then the overlay runs as usual.
    kc_call "create realm $KC_REALM" create realms -s "realm=$KC_REALM" -s enabled=true </dev/null
    created realm "$KC_REALM"
  else
    grep -qi 'not found' "$WORK/kc.err" && die 1 "realm '$KC_REALM' not found at $KC_URL; the Keycloak team creates it"
    show_kc_error
    die 1 "read realm $KC_REALM: kcadm exited $rc"
  fi
fi

# --- preflight 8: one realm serves one system; Keycloak's built-in scopes are there ----------
load_scopes
other=$(jq -r --arg mine "$AUDIENCE_SCOPE" \
  'first(.[] | .name | select(endswith("-audience") and . != $mine)) // empty' <<<"$SCOPES_JSON")
[ -z "$other" ] || die 1 "realm '$KC_REALM' holds another system's audience scope '$other'; one realm serves one system"
for builtin in basic roles; do
  [ -n "$(scope_id "$builtin")" ] \
    || die 1 "realm '$KC_REALM' has no client scope '$builtin' (Keycloak's built-in); the Keycloak team restores it"
done

# --- the overlay ----------------------------------------------------------------------------
if [ "$MODE" = remove-test-client ]; then
  remove_test_client
  printf 'overlay: %s changes\n' "$CHANGES"
  exit 0
fi

ensure_audience_scope
[ "$TENANCY" != tenant-realm ] || ensure_tenant_scope
if [ "$TENANCY" = shared-realm ]; then
  ensure_organizations
  ensure_organization_scope
fi
ensure_realm_default_scopes
ensure_roles
ensure_gateway_client
ensure_mobile_client
AUDIT_UUID=""
if [ "$AUDIT_CONSOLE" = 1 ]; then
  ensure_console_client "$AUDIT_CONSOLE_CLIENT_ID" "$AUDIT_CONSOLE_BASE_URL" auditor
  AUDIT_UUID=$CONSOLE_UUID
  tenancy_client_extras "$AUDIT_UUID" "$AUDIT_CONSOLE_CLIENT_ID" organization
fi
REGISTRY_UUID=""
if [ "$REGISTRY_CONSOLE" = 1 ]; then
  ensure_console_client "$REGISTRY_CONSOLE_CLIENT_ID" "$REGISTRY_CONSOLE_BASE_URL" platform-admin
  REGISTRY_UUID=$CONSOLE_UUID
fi
ensure_realm_security
if [ "$MODE" = test-client ]; then
  ensure_test_client
  ensure_test_user
fi
[ -z "$API_SLUG" ] || ensure_api_client

printf 'secret: read it in the admin console (Clients \xe2\x80\xba %s \xe2\x80\xba Credentials) or with kcadm get clients/%s/client-secret; it goes into the gateway'"'"'s secret store, never into a file in git\n' \
  "$GATEWAY_CLIENT_ID" "$GATEWAY_UUID"
if [ "$AUDIT_CONSOLE" = 1 ]; then
  printf 'secret: the audit console client secret: admin console (Clients \xe2\x80\xba %s \xe2\x80\xba Credentials) or kcadm get clients/%s/client-secret; it goes into the audit service'"'"'s secret store as AUDIT_CONSOLE_CLIENT_SECRET, never into a file in git\n' \
    "$AUDIT_CONSOLE_CLIENT_ID" "$AUDIT_UUID"
fi
if [ "$REGISTRY_CONSOLE" = 1 ]; then
  printf 'secret: the registry console client secret: admin console (Clients \xe2\x80\xba %s \xe2\x80\xba Credentials) or kcadm get clients/%s/client-secret; it goes into the registry'"'"'s secret store as REGISTRY_CONSOLE_CLIENT_SECRET, never into a file in git\n' \
    "$REGISTRY_CONSOLE_CLIENT_ID" "$REGISTRY_UUID"
fi
if [ -n "$API_SLUG" ]; then
  if [ "$API_CLIENT_AUTH" = private-key-jwt ]; then
    printf 'secret: none for api-%s: it signs in with a private key JWT against %s\n' "$API_SLUG" "$API_CLIENT_JWKS_URL"
  else
    printf 'secret: the api-%s client secret: admin console (Clients \xe2\x80\xba api-%s \xe2\x80\xba Credentials) or kcadm get clients/%s/client-secret; hand it to the tenant once, never into a file in git\n' \
      "$API_SLUG" "$API_SLUG" "$API_UUID"
  fi
fi
printf 'overlay: %s changes\n' "$CHANGES"
