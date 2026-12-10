#!/usr/bin/env bash
# The demo's Keycloak seed: a one-shot that runs after the overlay one-shot (docker-compose.yml, services overlay and
# seed, both on the overlay's image: Keycloak's kcadm.sh with jq). Local only.
#
#   1. The demo users, each with one realm role and the password DEMO_USER_PASSWORD (not temporary, no required
#      action, complete for the realm's User Profile): patient1 (patient), doctor1 (doctor), admin1 (admin, for
#      reporting's admin route), auditor1 (auditor, and nothing else: the audit console), viewer1 (analytics-viewer) and
#      analyst1 (analytics-admin: the analytics service's two role segments, GUIDE §19). SEED_EXTRA_USERS adds
#      more, each "<username>:<realm role>:<first name>", separated by spaces (docker-compose.tenancy.yml:
#      platform-admin1:platform-admin:Platform, the tenant registry's admin); unset, nothing more.
#   2. The client secrets the gateway and the audit console sign in with, read from Keycloak (the overlay makes the
#      clients and prints only a hint; it never writes a secret to a file) and written to the shared volume at
#      /secrets: gateway/GATEWAY_CLIENT_SECRET and audit/AUDIT_CONSOLE_CLIENT_SECRET, owned by uid 10001 (the two
#      images' user), mode 0400. Each service mounts its own directory and reads it with
#      SPRING_CONFIG_IMPORT=optional:configtree:<dir>/, so the secret is never in compose, the environment or git.
#
# Idempotent: an existing user keeps its password (it is set on creation only) and gets its role if it lacks it;
# the secrets are written again on every run. Prints one line per user and per secret, never a secret.
# Environment: KC_URL, KC_ADMIN_USER, KC_ADMIN_PASSWORD (the master admin), KC_REALM, GATEWAY_CLIENT_ID,
# AUDIT_CONSOLE_CLIENT_ID, DEMO_USER_PASSWORD; SECRETS_DIR (default /secrets); SECRET_OWNER (default 10001:10001);
# SEED_EXTRA_USERS (default none).
set -u -o pipefail

for v in KC_URL KC_ADMIN_USER KC_ADMIN_PASSWORD KC_REALM GATEWAY_CLIENT_ID AUDIT_CONSOLE_CLIENT_ID DEMO_USER_PASSWORD; do
  [ -n "${!v:-}" ] || { echo "FAIL seed: $v is not set" >&2; exit 2; }
done
SECRETS_DIR=${SECRETS_DIR:-/secrets}
SECRET_OWNER=${SECRET_OWNER:-10001:10001}
KCADM=${KCADM:-/opt/keycloak/bin/kcadm.sh}
WORK=$(mktemp -d) || exit 1
chmod 700 "$WORK"
trap 'rm -rf "$WORK"' EXIT

die() { echo "FAIL seed: $*" >&2; sed 's/^/  kcadm: /' "$WORK/kc.err" >&2 2>/dev/null; exit 1; }
kc() { "$KCADM" "$@" --config "$WORK/kcadm.config" 2>"$WORK/kc.err"; }

# The admin's password reaches kcadm through KC_CLI_PASSWORD, for this one call.
KC_CLI_PASSWORD=$KC_ADMIN_PASSWORD kc config credentials --server "$KC_URL" --realm master --user "$KC_ADMIN_USER" \
  </dev/null >/dev/null || die "cannot sign in to $KC_URL"

# user NAME ROLE FIRST: the user, its password (on creation only) and its realm role.
user() {
  local name=$1 role=$2 first=$3 id body
  id=$(kc get users -r "$KC_REALM" -q "username=$name" -q exact=true </dev/null | jq -r 'first(.[].id) // empty') \
    || die "read user $name"
  if [ -z "$id" ]; then
    body=$(jq -cn --arg u "$name" --arg f "$first" '{username: $u, enabled: true, email: ($u + "@demo.invalid"),
      emailVerified: true, firstName: $f, lastName: "Demo", requiredActions: []}')
    id=$(kc create users -r "$KC_REALM" -f - -i <<<"$body") || die "create user $name"
    # The password as a JSON body on stdin, built by jq from the environment: never a command line.
    jq -cn '{type: "password", value: env.DEMO_USER_PASSWORD, temporary: false}' \
      | kc update "users/$id/reset-password" -r "$KC_REALM" -f - >/dev/null \
      || die "set the password of $name (does DEMO_USER_PASSWORD meet the realm's password policy: 12 characters or more, not the username?)"
    echo "created user $name"
  else
    echo "kept user $name"
  fi
  if ! kc get "users/$id/role-mappings/realm" -r "$KC_REALM" </dev/null | jq -e --arg r "$role" 'any(.[]; .name == $r)' >/dev/null; then
    kc add-roles -r "$KC_REALM" --uusername "$name" --rolename "$role" </dev/null >/dev/null || die "give $name the role $role"
    echo "added role $role to $name"
  fi
}

# secret CLIENT_ID DIR FILE: the client's secret, written to SECRETS_DIR/DIR/FILE for uid SECRET_OWNER only.
secret() {
  local client=$1 dir=$SECRETS_DIR/$2 file=$3 id value
  id=$(kc get clients -r "$KC_REALM" -q "clientId=$client" --fields id </dev/null | jq -r 'first(.[].id) // empty') \
    || die "read client $client"
  [ -n "$id" ] || die "no client $client in realm $KC_REALM (did the overlay run?)"
  value=$(kc get "clients/$id/client-secret" -r "$KC_REALM" </dev/null | jq -r '.value // empty') || die "read the secret of $client"
  [ -n "$value" ] || die "client $client has no secret"
  mkdir -p "$dir" || die "cannot create $dir"
  # No newline: the file's content is the value.
  (umask 077 && printf '%s' "$value" > "$dir/$file") || die "cannot write $dir/$file"
  chown -R "$SECRET_OWNER" "$dir" && chmod 0500 "$dir" && chmod 0400 "$dir/$file" || die "cannot hand $dir to $SECRET_OWNER"
  echo "wrote the secret of $client to ${dir#"$SECRETS_DIR"/}/$file"
}

user patient1 patient Patient
user doctor1 doctor Doctor
user admin1 admin Admin
user auditor1 auditor Auditor
user viewer1 analytics-viewer Viewer
user analyst1 analytics-admin Analyst
for extra in ${SEED_EXTRA_USERS:-}; do
  IFS=: read -r name role first <<<"$extra"
  [ -n "$name" ] && [ -n "${role:-}" ] && [ -n "${first:-}" ] || die "SEED_EXTRA_USERS: '$extra' is not <username>:<role>:<first name>"
  user "$name" "$role" "$first"
done
secret "$GATEWAY_CLIENT_ID" gateway GATEWAY_CLIENT_SECRET
secret "$AUDIT_CONSOLE_CLIENT_ID" audit AUDIT_CONSOLE_CLIENT_SECRET
echo "seed: done"
