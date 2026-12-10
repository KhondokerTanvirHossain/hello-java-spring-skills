#!/usr/bin/env bash
# Local only: the analytics addendum of a demo database server's bootstrap (P52), run once by the Postgres image on its first
# start, after init-tenancy.sh (docker-compose.analytics-tenancy.yml sets ANALYTICS_DATABASES; without it this script does
# nothing, which is what the plain tenancy overlay gets). GUIDE §19, "The migrator's rights".
#
# For each "<database>:<service>" in ANALYTICS_DATABASES, connected to that database as the superuser:
#   sql/analytics-bootstrap-<service>.sql: a copy of the service's db/analytics/bootstrap-analytics.sql. It gives
#   migrator_<service> CREATE on the database (the publication), CREATEROLE (the CDC login) and REPLICATION (the login's
#   attribute), so the migrator's analytics step can keep the publication, the login and the heartbeat. The tenancy bootstrap
#   (init-tenancy.sh) made the migrator login; the addendum makes it too when it is missing.
# Prints one line per database; a failed statement stops the image's init (ON_ERROR_STOP).
set -u -o pipefail

SQL=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/sql

main() {
  local pair db service
  [ -n "${ANALYTICS_DATABASES:-}" ] || return 0
  for pair in $ANALYTICS_DATABASES; do
    db=${pair%%:*}
    service=${pair#*:}
    psql -v ON_ERROR_STOP=1 --no-psqlrc --quiet --username "$POSTGRES_USER" --no-password --dbname "$db" \
      -f "$SQL/analytics-bootstrap-$service.sql" || { echo "tenancy-init: FAIL analytics addendum for $db" >&2; return 1; }
    echo "tenancy-init: database $db has the analytics addendum for $service"
  done
}

main
