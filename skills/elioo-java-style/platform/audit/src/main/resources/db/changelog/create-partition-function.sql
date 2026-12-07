--liquibase formatted sql

--changeset elioo:2026-12-06-create-partition-function splitStatements:false
--comment: Makes the monthly partitions of audit_event and activity_record, and moves a month's rows out of the default partition.
-- Run by the migration and by the retention run mode, as the owner; the runtime user cannot execute it.
-- A month that already has rows in the default partition cannot simply be created as a partition (Postgres
-- scans the default and refuses): the table is made detached, the month's rows are moved into it, then it
-- is attached, all inside this one call. A month that already has its partition is left as it is.
CREATE FUNCTION audit.ensure_month_partitions(p_parent regclass, p_first_month date, p_months int)
RETURNS void
LANGUAGE plpgsql
AS $function$
DECLARE
    v_schema   text;
    v_table    text;
    v_default  text;
    v_month    date;
    v_from     timestamptz;
    v_to       timestamptz;
    v_child    text;
    v_has_rows boolean;
BEGIN
    IF p_first_month <> date_trunc('month', p_first_month)::date THEN
        RAISE EXCEPTION 'p_first_month must be the first day of a month, got %', p_first_month;
    END IF;
    IF p_months < 1 THEN
        RAISE EXCEPTION 'p_months must be at least 1, got %', p_months;
    END IF;

    SELECT n.nspname, c.relname INTO v_schema, v_table
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE c.oid = p_parent AND c.relkind = 'p';
    IF v_table IS NULL THEN
        RAISE EXCEPTION '% is not a partitioned table', p_parent;
    END IF;
    v_default := format('%I.%I', v_schema, v_table || '_default');

    FOR i IN 0 .. p_months - 1 LOOP
        v_month := (p_first_month + make_interval(months => i))::date;
        v_from := v_month::timestamp AT TIME ZONE 'UTC';
        v_to := (v_month + interval '1 month')::timestamp AT TIME ZONE 'UTC';
        v_child := v_table || to_char(v_month, '"_y"YYYY"m"MM');

        IF to_regclass(format('%I.%I', v_schema, v_child)) IS NOT NULL THEN
            CONTINUE;
        END IF;

        EXECUTE format('SELECT EXISTS (SELECT 1 FROM %s WHERE occurred_at >= %L AND occurred_at < %L)',
                       v_default, v_from, v_to) INTO v_has_rows;
        IF v_has_rows THEN
            EXECUTE format('CREATE TABLE %I.%I (LIKE %s INCLUDING DEFAULTS INCLUDING CONSTRAINTS)',
                           v_schema, v_child, p_parent);
            EXECUTE format('WITH moved AS (DELETE FROM %s WHERE occurred_at >= %L AND occurred_at < %L RETURNING *)'
                           || ' INSERT INTO %I.%I SELECT * FROM moved',
                           v_default, v_from, v_to, v_schema, v_child);
            EXECUTE format('ALTER TABLE %s ATTACH PARTITION %I.%I FOR VALUES FROM (%L) TO (%L)',
                           p_parent, v_schema, v_child, v_from, v_to);
        ELSE
            EXECUTE format('CREATE TABLE %I.%I PARTITION OF %s FOR VALUES FROM (%L) TO (%L)',
                           v_schema, v_child, p_parent, v_from, v_to);
        END IF;
    END LOOP;
END
$function$;

REVOKE EXECUTE ON FUNCTION audit.ensure_month_partitions(regclass, date, int) FROM PUBLIC;

COMMENT ON FUNCTION audit.ensure_month_partitions(regclass, date, int) IS 'Creates <parent>_yYYYYmMM for each of p_months months from p_first_month, moving a month''s rows out of the default partition first (GUIDE §17). Owner only.';

--rollback DROP FUNCTION audit.ensure_month_partitions(regclass, date, int);

--changeset elioo:2026-12-06-create-first-partitions
--comment: The current month and the three after it, on both partitioned tables.
SELECT audit.ensure_month_partitions('audit.audit_event', date_trunc('month', now() AT TIME ZONE 'UTC')::date, 4);
SELECT audit.ensure_month_partitions('audit.activity_record', date_trunc('month', now() AT TIME ZONE 'UTC')::date, 4);

--rollback empty
