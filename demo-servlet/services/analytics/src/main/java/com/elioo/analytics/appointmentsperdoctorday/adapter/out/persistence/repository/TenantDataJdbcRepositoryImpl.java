package com.elioo.analytics.appointmentsperdoctorday.adapter.out.persistence.repository;

import java.util.List;
import java.util.regex.Pattern;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * SQL for removing a tenant's rows (P52, R19).
 *
 * <p>In one transaction: {@code set_config('app.tenant', slug, true)} first, so the row-level security of the
 * service's login bounds every statement to that tenant; then the refresh's advisory lock, taken waiting, so a refresh
 * never recounts the tenant's rows while they are being deleted (a refresh that finds the lock held answers 0 and runs
 * again next interval); then one {@code DELETE} per table. The tables are not named here: they are every table of the
 * schemas {@code raw} and {@code report} that has a {@code tenant_id}, read from {@code information_schema.columns}, so a
 * table a later changeset adds is covered. Base tables only: a view over them (one with a {@code tenant_id} too) holds
 * no rows of its own, and a {@code DELETE} through it would fail the removal. The names come from the catalog, are checked against a plain-identifier
 * pattern and quoted before they go into a statement. Each {@code DELETE} also names the tenant, so the bound is stated
 * twice: by the policy and by the statement.
 */
@Repository
public class TenantDataJdbcRepositoryImpl implements TenantDataJdbcRepository {

    private static final Pattern IDENTIFIER = Pattern.compile("[a-z_][a-z0-9_]*");

    private static final String SET_TENANT = "SELECT set_config('app.tenant', ?, true)";

    private static final String LOCK =
            "SELECT pg_advisory_xact_lock(hashtext('report.appointments_per_doctor_day'))";

    private static final String TABLES = """
            SELECT c.table_schema, c.table_name
            FROM information_schema.columns c
            JOIN information_schema.tables t ON t.table_schema = c.table_schema AND t.table_name = c.table_name
            WHERE c.table_schema IN ('raw', 'report') AND c.column_name = 'tenant_id' AND t.table_type = 'BASE TABLE'
            ORDER BY c.table_schema, c.table_name
            """;

    private final JdbcClient jdbcClient;

    public TenantDataJdbcRepositoryImpl(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    @Override
    @Transactional
    public int removeTenantRows(String slug) {
        jdbcClient.sql(SET_TENANT).param(slug).query(String.class).optional();
        jdbcClient.sql(LOCK).query().singleRow();
        List<String> tables = jdbcClient.sql(TABLES)
                .query((rs, rowNum) -> quoted(rs.getString("table_schema"), rs.getString("table_name")))
                .list();
        int deleted = 0;
        for (String table : tables) {
            deleted += jdbcClient.sql("DELETE FROM " + table + " WHERE tenant_id = ?").param(slug).update();
        }
        return deleted;
    }

    private static String quoted(String schema, String table) {
        if (!IDENTIFIER.matcher(schema).matches() || !IDENTIFIER.matcher(table).matches()) {
            throw new IllegalStateException("A table name is no plain identifier");
        }
        return "\"" + schema + "\".\"" + table + "\"";
    }
}
