-- Analytics bootstrap addendum (P52, R-3b). A DBA runs it once per database, as a superuser, AFTER the tenancy
-- bootstrap (db/tenancy/bootstrap.sql) when the service has tenancy, or after creating the service's migrator login
-- when it has none; the kit's tests run it too (no kit docker-compose.yml does). It is idempotent: a second run changes nothing.
--
-- Why: the migrate step (CdcPublication) creates the CDC login, the column grants and the publication as the
-- migrator, and a plain migrator login (all the tenancy bootstrap makes) may do none of that. Each grant below is one
-- thing the step does:
--
--   CREATE ON DATABASE    CREATE PUBLICATION needs CREATE on the current database, and so does the first run's
--                         CREATE SCHEMA platform when the service has no tenancy bootstrap.
--   CONNECT ... WITH GRANT OPTION
--                         the step grants CONNECT on this database to cdc_appointment; a role that does not own the
--                         database may pass CONNECT on only with the grant option.
--   CREATEROLE            the step creates cdc_appointment when it is missing and sets its password on every run
--                         (a rotation). On PostgreSQL 16 and later CREATEROLE manages only the roles it created or
--                         holds ADMIN on, so the migrator can never touch another role with it.
--   REPLICATION           the CDC login is created with REPLICATION (elioo.analytics.replication-grant=attribute,
--                         the default), and a role can only give an attribute it holds itself. Pick ONE of the
--                         two alternatives below.
--
-- The cost: the deploy-time credential is wider. A leaked migrator password can now create logins and objects in the
-- database, and with REPLICATION it reaches the whole cluster, not only this database: REPLICATION is a cluster-wide
-- attribute, so if pg_hba.conf allows a replication connection for the login it can stream or take a physical base
-- backup of every database, including other services' data and role password hashes on a shared cluster. Mitigation:
-- no replication entry in pg_hba.conf for migrator_*, and on shared clusters prefer alternative B or the stricter
-- option, for later: the DBA creates cdc_appointment (LOGIN, REPLICATION, a password) and the publication
-- analytics_appointment once, and the migrator keeps neither right; the step would then only grant columns and ALTER
-- the publication it was given.
--
-- The migrator login is the one the tenancy bootstrap makes, migrator_appointment, quoted as it is there: a service's
-- name may hold a '-'. Roles are cluster-wide, the database grant belongs to the database this script runs in.

DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'migrator_appointment') THEN
        CREATE ROLE "migrator_appointment" LOGIN;
    END IF;
END
$$;

DO $$
BEGIN
    EXECUTE format('GRANT CREATE ON DATABASE %I TO "migrator_appointment"', current_database());
END
$$;

-- CONNECT on the database, with the right to pass it on: the step grants CONNECT to cdc_appointment (so the DBA can
-- later REVOKE CONNECT FROM PUBLIC, GO-LIVE), and only an owner or a holder of the grant option may grant it.
DO $$
BEGIN
    EXECUTE format('GRANT CONNECT ON DATABASE %I TO "migrator_appointment" WITH GRANT OPTION', current_database());
END
$$;

ALTER ROLE "migrator_appointment" CREATEROLE;

-- Alternative A (the default, elioo.analytics.replication-grant=attribute): the migrator holds REPLICATION itself.
-- Not available where the platform withholds the attribute (a managed service): use alternative B there.
ALTER ROLE "migrator_appointment" REPLICATION;

-- Alternative B (elioo.analytics.replication-grant=<role>, for example rds_replication): the migrator may hand out that
-- role, so it needs ADMIN OPTION on it. Comment out alternative A, and the line below goes live.
-- GRANT rds_replication TO "migrator_appointment" WITH ADMIN OPTION;
