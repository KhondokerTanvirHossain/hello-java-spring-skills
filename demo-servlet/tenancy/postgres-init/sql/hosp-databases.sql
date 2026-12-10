-- Local only (docker-compose.tenancy.yml, hosp-postgres): the own databases of the tenant hosp, one per bounded context
-- (R11: one database holds at most one context of a tenant). Run once, as the superuser, connected to the database
-- "postgres", before init-tenancy.sh bootstraps each of them. The aliases appointment-hosp and reporting-hosp name them.
CREATE DATABASE appointment;
CREATE DATABASE reporting;
