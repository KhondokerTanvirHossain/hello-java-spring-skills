package com.elioo.analytics.appointmentsperdoctorday.adapter.out.persistence.repository;

import java.util.regex.Pattern;

import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * SQL for removing a tenant's rows (P52, R19).
 *
 * <p>In the adapter's transaction: {@code set_config('app.tenant', slug, true)} first, so the row-level security of the
 * service's login bounds every statement to that tenant; then the refresh's advisory lock, taken waiting, so a refresh
 * never recounts the tenant's rows while they are being deleted (a refresh that finds the lock held answers 0 and runs
 * again next interval); then one {@code DELETE} per table. The tables are not named here: they are every table of the
 * schemas {@code raw} and {@code report} that has a {@code tenant_id}, read from {@code information_schema.columns}, so a
 * table a later changeset adds is covered. Base tables only: a view over them (one with a {@code tenant_id} too) holds
 * no rows of its own, and a {@code DELETE} through it would fail the removal. The names come from the catalog, are checked against a plain-identifier
 * pattern and quoted before they go into a statement. Each {@code DELETE} also names the tenant, so the bound is stated
 * twice: by the policy and by the statement.
 *
 * <p>The names are read to the end ({@code collectList()}) before the first {@code DELETE}: the statements share the
 * transaction's one connection, which takes a statement only once the last one's rows are all read (GUIDE §16).
 */
@Repository
public class TenantDataR2dbcRepositoryImpl implements TenantDataR2dbcRepository {

    private static final Pattern IDENTIFIER = Pattern.compile("[a-z_][a-z0-9_]*");

    private static final String SET_TENANT = "SELECT set_config('app.tenant', :slug, true)";

    private static final String LOCK =
            "SELECT pg_advisory_xact_lock(hashtext('report.appointments_per_doctor_day'))";

    private static final String TABLES = """
            SELECT c.table_schema, c.table_name
            FROM information_schema.columns c
            JOIN information_schema.tables t ON t.table_schema = c.table_schema AND t.table_name = c.table_name
            WHERE c.table_schema IN ('raw', 'report') AND c.column_name = 'tenant_id' AND t.table_type = 'BASE TABLE'
            ORDER BY c.table_schema, c.table_name
            """;

    private final DatabaseClient databaseClient;

    public TenantDataR2dbcRepositoryImpl(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    @Override
    public Mono<Integer> removeTenantRows(String slug) {
        return databaseClient.sql(SET_TENANT).bind("slug", slug).fetch().all()
                .then(databaseClient.sql(LOCK).fetch().all().then())
                .thenMany(Flux.defer(() -> databaseClient.sql(TABLES)
                        .map(row -> quoted(row.get("table_schema", String.class), row.get("table_name", String.class)))
                        .all()
                        .collectList()
                        .flatMapMany(Flux::fromIterable)))
                .concatMap(table -> databaseClient.sql("DELETE FROM " + table + " WHERE tenant_id = :slug")
                        .bind("slug", slug).fetch().rowsUpdated())
                .reduce(0L, Long::sum)
                .map(Long::intValue);
    }

    private static String quoted(String schema, String table) {
        if (!IDENTIFIER.matcher(schema).matches() || !IDENTIFIER.matcher(table).matches()) {
            throw new IllegalStateException("A table name is no plain identifier");
        }
        return "\"" + schema + "\".\"" + table + "\"";
    }
}
