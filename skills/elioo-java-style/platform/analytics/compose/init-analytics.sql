-- The analytics database's logins and roles (P52, R11). Run once, as a superuser (ALTER DATABASE ... OWNER TO needs one), against the
-- database "analytics" (the Postgres image runs it from /docker-entrypoint-initdb.d; a managed database
-- gets the same statements from its provisioning). Safe to run again, and on another database of the
-- same cluster: a role that exists is left alone.
--
-- LOCAL ONLY: every password equals its login name. A real environment sets its own through its secret
-- store, and the connector and the service read them from there.
--
--   migrator_analytics  owns the database "analytics" (R-8b), the schemas raw and report and the report tables; runs
--                       the changelog. Owning the database is what lets a migrate deploy create the schemas and
--                       Liquibase's own tables in public (Postgres 15 and later give no one else CREATE there):
--                       a database anyone else owns makes the deploy exit 1, "permission denied for schema public".
--   raw_owner           NOLOGIN; owns every raw table. It has no CREATE on raw, so no one can use it to
--                       add a table.
--   sink_analytics      the Debezium sink's login. A member of raw_owner, so it can add a column to a raw
--                       table (schema.evolution=basic), but it can never create a table. A member of raw_owner is
--                       also an owner for Postgres's purposes, so the sink can DROP a raw table or switch off
--                       (NO FORCE) its row-level security: the sink is trusted with raw, and the pipeline does not
--                       defend against its own login. Its credentials stay in the Connect secret and nowhere else.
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
    -- The migrator owns the database it runs in (R-8b): it creates the schemas raw and report, and Liquibase's tables
    -- in public, which the database's owner owns.
    EXECUTE format('ALTER DATABASE %I OWNER TO migrator_analytics', current_database());
END
$$;

-- The migrator becomes a member of raw_owner to hand it each new raw table.
GRANT raw_owner TO migrator_analytics;
