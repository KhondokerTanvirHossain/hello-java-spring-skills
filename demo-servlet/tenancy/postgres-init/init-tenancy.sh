#!/usr/bin/env bash
# Local only: the tenancy bootstrap of a demo database server, run once by the Postgres image on its first start
# (docker-compose.tenancy.yml mounts this folder at /docker-entrypoint-initdb.d/; the image runs this script and ignores
# the sql/ folder, whose files only this script runs). GUIDE §18, "Bootstrap".
#
# For each "<database>:<service>" in TENANCY_DATABASES, connected to that database as the superuser, in this order:
#   1. sql/bootstrap-<service>.sql: plan 1's bootstrap.sql for the service (a copy of the service's
#      db/tenancy/bootstrap.sql): app_<service>, migrator_<service>, tenant_owner, ref_reader, tenant_platform, the
#      schemas no_tenant, ref and platform;
#   2. sql/context-db-bootstrap.sql: the tenant registry's login tenant_provisioner (a copy of
#      platform/tenant-registry/docker/context-db-bootstrap.sql), with DBNAME set to the database. Its CREATE ROLE is
#      not idempotent and a role belongs to the whole server: in a second database of the same server (hosp-postgres)
#      the role exists, and only the rest of the file runs (the grants, CREATE on this database among them);
#   3. the two logins' passwords, which bootstrap.sql leaves to be set out of band: app_<service>_local and
#      migrator_<service>_local (throw-away values for a developer's machine, as tenant_provisioner_local is).
# With TENANCY_CREATE_DATABASES=true it first runs sql/hosp-databases.sql in the database "postgres".
# Prints one line per step; a failed statement stops the image's init (ON_ERROR_STOP), so the container never starts
# half bootstrapped.
set -u -o pipefail

SQL=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/sql

run_sql() {
  local db=$1
  shift
  psql -v ON_ERROR_STOP=1 --no-psqlrc --quiet --username "$POSTGRES_USER" --no-password --dbname "$db" "$@"
}

bootstrap() {
  local db=$1 service=$2
  run_sql "$db" -f "$SQL/bootstrap-$service.sql" || return 1
  if [ "$(run_sql "$db" -tAc "SELECT 1 FROM pg_roles WHERE rolname = 'tenant_provisioner'")" = 1 ]; then
    grep -v '^CREATE ROLE tenant_provisioner ' "$SQL/context-db-bootstrap.sql" | run_sql "$db" -v DBNAME="$db" || return 1
  else
    run_sql "$db" -v DBNAME="$db" -f "$SQL/context-db-bootstrap.sql" || return 1
  fi
  run_sql "$db" -v app="app_$service" -v app_pw="app_${service}_local" \
    -v migrator="migrator_$service" -v migrator_pw="migrator_${service}_local" <<'SQL' || return 1
ALTER ROLE :"app" PASSWORD :'app_pw';
ALTER ROLE :"migrator" PASSWORD :'migrator_pw';
SQL
  echo "tenancy-init: database $db bootstrapped for $service"
}

main() {
  local pair
  if [ "${TENANCY_CREATE_DATABASES:-false}" = true ]; then
    run_sql postgres -f "$SQL/hosp-databases.sql" || return 1
    echo "tenancy-init: databases created"
  fi
  [ -n "${TENANCY_DATABASES:-}" ] || { echo "tenancy-init: TENANCY_DATABASES is not set" >&2; return 1; }
  for pair in $TENANCY_DATABASES; do
    bootstrap "${pair%%:*}" "${pair#*:}" || { echo "tenancy-init: FAIL bootstrapping ${pair%%:*}" >&2; return 1; }
  done
}

main
