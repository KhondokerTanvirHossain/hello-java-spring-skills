#!/usr/bin/env bash
# The demo's four tenants (P51), a one-shot of docker-compose.tenancy.yml (service tenant-seed, on the Keycloak overlay's
# image: kcadm.sh, jq and bash; the image has no curl, so the registry's API is spoken over bash's /dev/tcp). It runs once
# the tenant registry and both migrators are healthy. Local only.
#
#   1. A platform-admin1 token from realm demo (the overlay's test client demo-api-conformance: direct grants, and the
#      audience scope, so aud holds demo-api, the registry's REGISTRY_JWT_AUDIENCE).
#   2. Each tenant of tenancy/tenants/ (acme, beta, hosp, partner) is created through the registry's API unless it exists;
#      then each is waited for, up to ACTIVE_TIMEOUT seconds (180) each, until its status is active: the registry made its
#      identity, its schemas, the migrators reported, its first admin, and it published it on platform.tenant.v1.
#   3. In the realms t-acme and t-hosp: the overlay again, as the registry ran it (TENANCY=tenant-realm, TENANT_ID,
#      KC_REALM=t-<slug>, GATEWAY_ORIGINS from the tenant's hosts and GATEWAY_ORIGIN, the registry's
#      keycloak.gateway-origin), with --test-client, so each realm has the conformance client demo-api-conformance.
#   4. There, the users patient1 (patient) and doctor1 (doctor), password DEMO_USER_PASSWORD; in t-acme also viewer-acme
#      (analytics-viewer, P52: the analytics service's viewer route, the reports of tenant acme).
#   5. In realm demo, beta-patient1 (patient) and beta-doctor1 (doctor), members of the organization beta, and viewer-beta
#      (analytics-viewer, P52), a member too.
#   6. A check that api-partner's service account holds the realm role doctor (the registry's keycloak.api-client-roles).
#
# Idempotent: an existing tenant is kept and waited for, an existing user keeps its password (set on creation only) and
# gets its role and membership if it lacks them, and the overlay merges. Prints one line per step, never a secret or a
# token. Exit 0 done; 1 "FAIL tenant-seed: <reason>"; 2 a missing setting.
# Environment: KC_URL, KC_ADMIN_USER, KC_ADMIN_PASSWORD (the master admin), REGISTRY_URL (http://host:port),
# DEMO_USER_PASSWORD, GATEWAY_ORIGIN (http://{host}:<port>); TENANTS_DIR (/tenancy/tenants), OVERLAY_ENV
# (/tenancy/overlay.env), OVERLAY_DIR (/overlay), KCADM (/opt/keycloak/bin/kcadm.sh), SHARED_REALM (demo), PLATFORM_ADMIN
# (platform-admin1), CONFORMANCE_CLIENT (demo-api-conformance), ACTIVE_TIMEOUT (180).
set -u -o pipefail

for v in KC_URL KC_ADMIN_USER KC_ADMIN_PASSWORD REGISTRY_URL DEMO_USER_PASSWORD GATEWAY_ORIGIN; do
  [ -n "${!v:-}" ] || { echo "FAIL tenant-seed: $v is not set" >&2; exit 2; }
done
TENANTS_DIR=${TENANTS_DIR:-/tenancy/tenants}
OVERLAY_ENV=${OVERLAY_ENV:-/tenancy/overlay.env}
OVERLAY_DIR=${OVERLAY_DIR:-/overlay}
KCADM=${KCADM:-/opt/keycloak/bin/kcadm.sh}
SHARED_REALM=${SHARED_REALM:-demo}
PLATFORM_ADMIN=${PLATFORM_ADMIN:-platform-admin1}
CONFORMANCE_CLIENT=${CONFORMANCE_CLIENT:-demo-api-conformance}
ACTIVE_TIMEOUT=${ACTIVE_TIMEOUT:-180}
TENANTS="acme beta hosp partner"
WORK=$(mktemp -d) || exit 1
chmod 700 "$WORK"
trap 'rm -rf "$WORK"' EXIT

# die REASON: the failure line, then what the last kcadm call said on stderr (never a secret: kcadm prints none).
die() {
  echo "FAIL tenant-seed: $*" >&2
  [ -s "$WORK/kc.err" ] && sed 's/^/  kcadm: /' "$WORK/kc.err" >&2
  exit 1
}
kc() { "$KCADM" "$@" --config "$WORK/admin.config" 2>"$WORK/kc.err"; }

# --- HTTP over /dev/tcp (the image has no curl) ----------------------------------------------------------------------
TOKEN=""
TOKEN_AT=0
HTTP_STATUS=000

# http URL METHOD PATH [BODY_FILE] [CONTENT_TYPE]: one HTTP/1.0 exchange with the server of URL (http://host[:port]); the
# server closes the connection after its answer, so the body needs no chunked decoding. With BEARER=1 the token goes in
# the Authorization header, written to the socket only. Sets HTTP_STATUS; the body is in $WORK/body. Each line waits at
# most 30 s.
http() {
  local url=$1 method=$2 path=$3 file=${4:-} type=${5:-application/json} hostport host port length=0 line first=1 headers=1
  hostport=${url#http://}
  hostport=${hostport%%/*}
  host=${hostport%%:*}
  port=${hostport#*:}
  [ "$port" != "$hostport" ] || port=80
  : >"$WORK/body"
  : >"$WORK/kc.err"
  HTTP_STATUS=000
  [ -z "$file" ] || length=$(wc -c <"$file" | tr -d ' ')
  # The braces keep the 2>/dev/null to this one line: on exec itself it would silence the script's stderr from here on.
  { exec 3<>"/dev/tcp/$host/$port"; } 2>/dev/null || return 1
  {
    printf '%s %s HTTP/1.0\r\nHost: %s\r\nAccept: application/json\r\n' "$method" "$path" "$hostport"
    [ "${BEARER:-0}" != 1 ] || printf 'Authorization: Bearer %s\r\n' "$TOKEN"
    printf 'Content-Type: %s\r\nContent-Length: %s\r\n\r\n' "$type" "$length"
    [ -z "$file" ] || cat "$file"
  } >&3
  while IFS= read -r -t 30 line <&3 2>/dev/null || [ -n "$line" ]; do
    line=${line%$'\r'}
    if [ "$first" = 1 ]; then
      HTTP_STATUS=$(printf '%s\n' "$line" | cut -d' ' -f2)
      first=0
    elif [ "$headers" = 1 ]; then
      [ -n "$line" ] || headers=0
    else
      printf '%s\n' "$line" >>"$WORK/body"
    fi
    line=""
  done
  exec 3<&-
}

# api METHOD PATH [BODY_FILE]: a call to the registry's API with the platform admin's token.
api() { BEARER=1 http "$REGISTRY_URL" "$@"; }

# The answer's message (the envelope's), for a failure line; never a secret: the registry puts none in its messages.
message() { jq -r '.message // .error // empty' "$WORK/body" 2>/dev/null | head -c 300; }

# token: a fresh platform-admin token when the one held is older than 2 minutes (they live 5): Keycloak's direct grant
# through the conformance client. The form is built by jq from the environment into a file only this process reads, so
# neither the client's secret nor the password is ever on a command line.
token() {
  local now
  now=$(date +%s)
  [ -n "$TOKEN" ] && [ $((now - TOKEN_AT)) -lt 120 ] && return 0
  (umask 077 && CONFORMANCE_SECRET=$CONFORMANCE_SECRET jq -rn --arg c "$CONFORMANCE_CLIENT" --arg u "$PLATFORM_ADMIN" \
    '"grant_type=password&scope=openid&client_id=\($c | @uri)&client_secret=\(env.CONFORMANCE_SECRET | @uri)&username=\($u | @uri)&password=\(env.DEMO_USER_PASSWORD | @uri)"' \
    | tr -d '\n' >"$WORK/token-form") || die "build the token request"
  http "$KC_URL" POST "/realms/$SHARED_REALM/protocol/openid-connect/token" "$WORK/token-form" \
    application/x-www-form-urlencoded || die "Keycloak at $KC_URL does not answer"
  rm -f "$WORK/token-form"
  TOKEN=$(jq -r '.access_token // empty' "$WORK/body" 2>/dev/null)
  : >"$WORK/body"
  [ "$HTTP_STATUS" = 200 ] && [ -n "$TOKEN" ] \
    || die "cannot sign $PLATFORM_ADMIN in to realm $SHARED_REALM: HTTP $HTTP_STATUS (did the seed make it, with the role platform-admin?)"
  TOKEN_AT=$now
}

# --- Keycloak -----------------------------------------------------------------------------------------------------
# The admin's password reaches kcadm through KC_CLI_PASSWORD, for this one call.
KC_CLI_PASSWORD=$KC_ADMIN_PASSWORD kc config credentials --server "$KC_URL" --realm master --user "$KC_ADMIN_USER" \
  </dev/null >/dev/null || die "cannot sign in to $KC_URL"

# client_id REALM CLIENT: the client's internal id, empty when it is missing.
client_id() {
  kc get clients -r "$1" -q "clientId=$2" --fields id </dev/null | jq -r 'first(.[].id) // empty'
}

# user REALM NAME ROLE FIRST: the user (complete for the realm's User Profile), its password on creation only, and its
# realm role. Prints the user's id (its progress lines go to stderr).
user() {
  local realm=$1 name=$2 role=$3 first=$4 id body
  id=$(kc get users -r "$realm" -q "username=$name" -q exact=true </dev/null | jq -r 'first(.[].id) // empty') \
    || die "read user $name in $realm"
  if [ -z "$id" ]; then
    body=$(jq -cn --arg u "$name" --arg f "$first" --arg r "$realm" '{username: $u, enabled: true,
      email: ($u + "@" + $r + ".demo.invalid"), emailVerified: true, firstName: $f, lastName: "Demo", requiredActions: []}')
    id=$(kc create users -r "$realm" -f - -i <<<"$body") || die "create user $name in $realm"
    # The password as a JSON body on stdin, built by jq from the environment: never a command line.
    jq -cn '{type: "password", value: env.DEMO_USER_PASSWORD, temporary: false}' \
      | kc update "users/$id/reset-password" -r "$realm" -f - >/dev/null \
      || die "set the password of $name in $realm (does DEMO_USER_PASSWORD meet the realm's password policy?)"
    echo "created user $name in $realm" >&2
  else
    echo "kept user $name in $realm" >&2
  fi
  if ! kc get "users/$id/role-mappings/realm" -r "$realm" </dev/null | jq -e --arg r "$role" 'any(.[]; .name == $r)' >/dev/null; then
    kc add-roles -r "$realm" --uusername "$name" --rolename "$role" </dev/null >/dev/null || die "give $name the role $role in $realm"
    echo "added role $role to $name in $realm" >&2
  fi
  echo "$id"
}

# --- 1. the platform admin's token ----------------------------------------------------------------------------------
id=$(client_id "$SHARED_REALM" "$CONFORMANCE_CLIENT") || die "read client $CONFORMANCE_CLIENT"
[ -n "$id" ] || die "no client $CONFORMANCE_CLIENT in realm $SHARED_REALM (did the overlay run with --test-client?)"
CONFORMANCE_SECRET=$(kc get "clients/$id/client-secret" -r "$SHARED_REALM" </dev/null | jq -r '.value // empty') \
  || die "read the secret of $CONFORMANCE_CLIENT"
[ -n "$CONFORMANCE_SECRET" ] || die "client $CONFORMANCE_CLIENT has no secret"
token
echo "signed in $PLATFORM_ADMIN to realm $SHARED_REALM"

# --- 2. the tenants, each active ----------------------------------------------------------------------------------
# All four are created first, then waited for: the registry provisions them side by side.
for slug in $TENANTS; do
  file=$TENANTS_DIR/$slug.json
  [ -f "$file" ] || die "no $file"
  token
  api GET "/api/tenants/$slug" || die "the registry at $REGISTRY_URL does not answer"
  case $HTTP_STATUS in
    200) echo "kept tenant $slug ($(jq -r '.data.status' "$WORK/body"))" ;;
    404)
      api POST /api/tenants "$file" || die "the registry at $REGISTRY_URL does not answer"
      [ "$HTTP_STATUS" = 201 ] || die "create tenant $slug: HTTP $HTTP_STATUS $(message)"
      echo "created tenant $slug" ;;
    *) die "read tenant $slug: HTTP $HTTP_STATUS $(message)" ;;
  esac
done
for slug in $TENANTS; do
  waited=0
  while :; do
    token
    api GET "/api/tenants/$slug" || die "the registry at $REGISTRY_URL does not answer"
    [ "$HTTP_STATUS" = 200 ] || die "read tenant $slug: HTTP $HTTP_STATUS $(message)"
    status=$(jq -r '.data.status' "$WORK/body")
    case $status in
      active) break ;;
      provisioning) ;;
      *) die "tenant $slug is $status, not active" ;;
    esac
    if [ "$waited" -ge "$ACTIVE_TIMEOUT" ]; then
      echo "  steps: $(jq -r '[.data.steps[] | "\(.process)/\(.step)=\(.state)"] | join(" ")' "$WORK/body")" >&2
      die "tenant $slug is not active after ${ACTIVE_TIMEOUT}s"
    fi
    sleep 3
    waited=$((waited + 3))
  done
  echo "tenant $slug is active"
  jq -c '.data.tenant' "$WORK/body" >"$WORK/tenant-$slug.json"
done

# --- 3 and 4. the realm tenants: the conformance client, patient1 and doctor1 -------------------------------------
for slug in $TENANTS; do
  jq -e '.modes | index("realm")' "$WORK/tenant-$slug.json" >/dev/null || continue
  realm=$(jq -r '.identity.realm // empty' "$WORK/tenant-$slug.json")
  [ -n "$realm" ] || die "tenant $slug has no realm in its record"
  # The origins the registry gave the realm's gateway client: keycloak.gateway-origin with each of the tenant's hosts.
  origins=$(jq -r --arg o "$GATEWAY_ORIGIN" '[.hosts[] as $h | $o | sub("\\{host\\}"; $h)] | join(",")' "$WORK/tenant-$slug.json") \
    || die "the hosts of tenant $slug"
  [ -n "$origins" ] || die "tenant $slug has no hosts"
  # The admin account travels in the overlay's environment, never in a file; the test user's password the same way.
  if ! KC_URL=$KC_URL KC_REALM=$realm KC_ADMIN_REALM=master TENANCY=tenant-realm TENANT_ID=$slug \
       GATEWAY_ORIGINS=$origins GATEWAY_BASE_URL=${origins%%,*} KCADM=$KCADM \
       KC_ADMIN_USER=$KC_ADMIN_USER KC_ADMIN_PASSWORD=$KC_ADMIN_PASSWORD TEST_USER_PASSWORD=$DEMO_USER_PASSWORD \
       bash "$OVERLAY_DIR/apply-overlay.sh" --env "$OVERLAY_ENV" --test-client </dev/null >"$WORK/overlay.log" 2>&1; then
    grep -v -i 'secret' "$WORK/overlay.log" | tail -15 >&2
    die "the overlay in realm $realm"
  fi
  echo "overlay in realm $realm: $(grep -E '^overlay: [0-9]+ changes' "$WORK/overlay.log" | tail -1 | sed 's/^overlay: //')"
  user "$realm" patient1 patient Patient >/dev/null
  user "$realm" doctor1 doctor Doctor >/dev/null
  # P52: the analytics viewer of tenant acme (the realm has the role from overlay.env).
  [ "$slug" != acme ] || user "$realm" viewer-acme analytics-viewer Viewer >/dev/null
done

# --- 5. the organization tenant beta's members ----------------------------------------------------------------------
org=$(jq -r '.identity.organizationId // empty' "$WORK/tenant-beta.json")
[ -n "$org" ] || die "tenant beta has no organization in its record"
for pair in beta-patient1:patient beta-doctor1:doctor viewer-beta:analytics-viewer; do
  name=${pair%%:*}
  role=${pair#*:}
  first=$(printf '%s' "${role:0:1}" | tr '[:lower:]' '[:upper:]')${role:1}
  uid=$(user "$SHARED_REALM" "$name" "$role" "$first") && [ -n "$uid" ] || die "user $name in realm $SHARED_REALM"
  if kc get "organizations/$org/members" -r "$SHARED_REALM" -q first=0 -q max=1000 </dev/null \
       | jq -e --arg u "$uid" 'any(.[]; .id == $u)' >/dev/null; then
    echo "kept $name in organization beta"
  else
    jq -cn --arg u "$uid" '$u' | kc create "organizations/$org/members" -r "$SHARED_REALM" -f - >/dev/null \
      || die "add $name to organization beta"
    echo "added $name to organization beta"
  fi
done

# --- 6. the API client's role -----------------------------------------------------------------------------------------
id=$(client_id "$SHARED_REALM" api-partner) || die "read client api-partner"
[ -n "$id" ] || die "no client api-partner in realm $SHARED_REALM"
sa=$(kc get "clients/$id/service-account-user" -r "$SHARED_REALM" </dev/null | jq -r '.id // empty') \
  || die "read the service account of api-partner"
kc get "users/$sa/role-mappings/realm" -r "$SHARED_REALM" </dev/null | jq -e 'any(.[]; .name == "doctor")' >/dev/null \
  || die "api-partner's service account does not hold the realm role doctor"
echo "api-partner's service account holds the realm role doctor"
echo "tenant-seed: done"
