-- The analytics database's logins and roles (P52, R11). Run once, as the database's owner, against the
-- database "analytics" (the Postgres image runs it from /docker-entrypoint-initdb.d; a managed database
-- gets the same statements from its provisioning). Safe to run again, and on another database of the
-- same cluster: a role that exists is left alone.
--
-- LOCAL ONLY: every password equals its login name. A real environment sets its own through its secret
-- store, and the connector and the service read them from there.
--
--   migrator_analytics  owns the schemas raw and report and the report tables; runs the changelog.
--   raw_owner           NOLOGIN; owns every raw table. It has no CREATE on raw, so no one can use it to
--                       add a table.
--   sink_analytics      the Debezium sink's login. A member of raw_owner, so it can add a column to a raw
--                       table (schema.evolution=basic), but it can never create a table.
--   app_analytics       the service's login. It owns nothing; the changelog grants it what it may touch.
DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'migrator_analytics') THEN
        CREATE ROLE migrator_analytics LOGIN PASSWORD 'migrator_analytics';
    END IF;
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'raw_owner') THEN
        CREATE ROLE raw_owner NOLOGIN;
    END IF;
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'sink_analytics') THEN
        CREATE ROLE sink_analytics LOGIN PASSWORD 'sink_analytics' IN ROLE raw_owner;
    END IF;
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'app_analytics') THEN
        CREATE ROLE app_analytics LOGIN PASSWORD 'app_analytics';
    END IF;
    -- The migrator creates the schemas raw and report, so it needs CREATE on the database it runs in.
    EXECUTE format('GRANT CREATE ON DATABASE %I TO migrator_analytics', current_database());
END
$$;

-- The migrator becomes a member of raw_owner to hand it each new raw table.
GRANT raw_owner TO migrator_analytics;

-- Liquibase keeps its own tables in public, where Postgres 15 and later give no one but the owner CREATE.
GRANT CREATE ON SCHEMA public TO migrator_analytics;
