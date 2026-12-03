#!/usr/bin/env bash
# Sets an existing Keycloak realm up for the auth contract, with Keycloak's own kcadm.sh.
#
# Idempotent: every object is looked up by name, and a second run prints "overlay: 0 changes".
# It merges and never replaces, and raises and never lowers. It ensures:
#   - the audience scope <SYSTEM_AUDIENCE>-audience (an oidc-audience-mapper);
#   - basic, roles and the audience scope as realm default scopes;
#   - the realm roles in ROLES, compared regardless of case, created lower-case, never deleted.
#
# Usage: apply-overlay.sh [--env FILE]
#   --env FILE   the system's overlay file (default ./overlay.env; see overlay.env.example)
# Environment (never the file): KC_ADMIN_USER and KC_ADMIN_PASSWORD (a realm admin, signed in on
# KC_ADMIN_REALM); KCADM (a local kcadm.sh, else the stock image runs through docker run);
# KC_DOCKER_NETWORK (the docker network that reaches KC_URL); KEYCLOAK_IMAGE (the image whose
# kcadm.sh runs, default quay.io/keycloak/keycloak:26.8.2).
# Output: one line per action (created, changed, added, removed, kept), then
# "overlay: <n> changes". Exit 0 done; 1 "FAIL overlay: <reason>" (server unreachable, realm
# missing, another system's audience scope, a failed kcadm call); 2 usage or a refused input.
#
# Bash 3.2 compatible; needs jq, and docker unless KCADM is set.
# shellcheck source-path=SCRIPTDIR

set -u -o pipefail
PROG=overlay
HERE=$(cd "$(dirname "$0")" && pwd) || exit 2
# shellcheck source=overlay-lib.sh
. "$HERE/overlay-lib.sh"

usage() { echo "usage: $0 [--env FILE]" >&2; exit 2; }

# --- preflight 1: arguments ----------------------------------------------------------------
ENV_FILE=./overlay.env
MODE=apply
while [ $# -gt 0 ]; do
  case $1 in
    --env) [ $# -ge 2 ] || usage; ENV_FILE=$2; shift 2 ;;
    *) usage ;;
  esac
done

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

# --- preflight 5: the test client is never made in prod ---------------------------------------
if [ "$MODE" = test-client ] && [ "$ENVIRONMENT" = prod ]; then
  die 2 "--test-client is refused when ENVIRONMENT=prod"
fi

command -v jq >/dev/null 2>&1 || die 1 "jq is not installed"
if [ -z "${KCADM:-}" ]; then
  command -v docker >/dev/null 2>&1 || die 1 "docker is not installed (or set KCADM to a local kcadm.sh)"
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
  local id mapper diffs body key old new
  id=$(scope_id "$AUDIENCE_SCOPE")
  if [ -z "$id" ]; then
    body=$(jq -cn --arg name "$AUDIENCE_SCOPE" --arg aud "$SYSTEM_AUDIENCE" --argjson mapper "$AUDIENCE_MAPPER" \
      '{name: $name, protocol: "openid-connect", description: ("Puts " + $aud + " into the aud of access tokens and introspection"),
        protocolMappers: [$mapper]}')
    kc_call "create client scope $AUDIENCE_SCOPE" create client-scopes -r "$KC_REALM" -f - <<<"$body"
    created client-scope "$AUDIENCE_SCOPE"
    load_scopes
    return 0
  fi
  # Our mapper is the audience mapper for SYSTEM_AUDIENCE; a mapper for another audience stays.
  mapper=$(jq -c --arg id "$id" --arg aud "$SYSTEM_AUDIENCE" 'first(.[] | select(.id == $id) | .protocolMappers[]?
    | select(.protocolMapper == "oidc-audience-mapper" and .config["included.custom.audience"] == $aud)) // empty' <<<"$SCOPES_JSON")
  if [ -z "$mapper" ]; then
    kc_call "add the audience mapper to $AUDIENCE_SCOPE" \
      create "client-scopes/$id/protocol-mappers/models" -r "$KC_REALM" -f - <<<"$AUDIENCE_MAPPER"
    added client-scope "$AUDIENCE_SCOPE" protocolMappers audience
    return 0
  fi
  diffs=$(jq -r --argjson want "$AUDIENCE_CONFIG" '.config as $have | $want | to_entries[]
    | select($have[.key] != .value) | [.key, ($have[.key] // "(none)"), .value] | @tsv' <<<"$mapper")
  [ -n "$diffs" ] || return 0
  # PUT needs the whole mapper: the stored one with our config keys laid over it.
  body=$(jq -c --argjson want "$AUDIENCE_CONFIG" '.config += $want' <<<"$mapper")
  kc_call "update the audience mapper of $AUDIENCE_SCOPE" \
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
  for name in basic roles "$AUDIENCE_SCOPE"; do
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
  done 3<<<"$(split_list "$ROLES")"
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
  grep -qi 'not found' "$WORK/kc.err" && die 1 "realm '$KC_REALM' not found at $KC_URL; the Keycloak team creates it"
  show_kc_error
  die 1 "read realm $KC_REALM: kcadm exited $rc"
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
ensure_audience_scope
ensure_realm_default_scopes
ensure_roles

printf 'overlay: %s changes\n' "$CHANGES"
