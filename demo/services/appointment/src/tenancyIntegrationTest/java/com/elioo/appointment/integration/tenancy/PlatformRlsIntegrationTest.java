package com.elioo.appointment.integration.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.reactive.TransactionalOperator;

import com.elioo.appointment.core.config.DatabaseAliases;
import com.elioo.appointment.core.idempotency.IdempotencyProperties;
import com.elioo.appointment.core.idempotency.IdempotencyStore;
import com.elioo.appointment.core.security.TenantContext;
import com.elioo.appointment.integration.AbstractIntegrationTest;

import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryOptions;
import io.r2dbc.spi.R2dbcException;
import reactor.core.publisher.Mono;

/**
 * Row-level security on the {@code platform} tables (P51, R9): each tenant transaction writes its own tenant's rows
 * through {@code tenant_platform} without naming {@code tenant_id} (the column's default is {@code app.tenant}), reads
 * back only those, and cannot write another tenant's id; the relay and the cleanup jobs, as the app login with no role,
 * see every row. The {@code platform} tables are migrated into {@code shared-1} once ({@link TenancySql#migratePlatform}).
 * The servlet stack's test of the same name asks the same questions and expects the same answers.
 */
@DisplayName("Platform tables under row-level security")
@EnabledIf(value = "com.elioo.appointment.integration.TestTenancy#placesTenants",
        disabledReason = "The tenant data path: identity-only tenancy (isolation=rls) places no tenant (R20)")
class PlatformRlsIntegrationTest extends AbstractTenancyIntegrationTest {

    private static final Duration WAIT = Duration.ofSeconds(10);

    @Autowired
    private ReactiveTransactionManager transactions;

    @BeforeAll
    static void platformTables() throws SQLException {
        TenancySql.migratePlatform();
    }

    @BeforeEach
    void emptyPlatformTables() throws SQLException {
        try (Connection superuser = TenancySql.superuser(null); Statement statement = superuser.createStatement()) {
            statement.execute("TRUNCATE platform.outbox_event, platform.idempotency_key");
        }
    }

    private <T> T inTransactionOf(String tenant, Mono<T> work) {
        return TransactionalOperator.create(transactions).transactional(work)
                .contextWrite(TenantContext.with(tenant))
                .block(WAIT);
    }

    /** One outbox row and one idempotency key, written in the tenant's transaction; neither names the tenant. */
    private void writeRows(String tenant) {
        inTransactionOf(tenant, databaseClient.sql("INSERT INTO platform.outbox_event (id, topic, event_key, headers)"
                        + " VALUES (:id, 'meds.probe.v1', 'k', '{}'::jsonb)").bind("id", UUID.randomUUID()).then()
                .then(databaseClient.sql("INSERT INTO platform.idempotency_key (scope, idem_key, fingerprint)"
                        + " VALUES ('user-a', 'key-1', 'f')").then())
                .thenReturn(tenant));
    }

    /** What the app login itself, with no tenant role, reads: what the relay and the cleanup jobs see. */
    private List<String> asApp(String sql) throws SQLException {
        List<String> values = new ArrayList<>();
        try (Connection app = TenancySql.connect(null, TenancySql.APP_LOGIN, TenancySql.APP_PASSWORD);
                Statement statement = app.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                values.add(rs.getString(1));
            }
        }
        return values;
    }

    private static String sqlState(Throwable failure) {
        Throwable cause = failure;
        while (cause != null && !(cause instanceof R2dbcException)) {
            cause = cause.getCause();
        }
        assertThat(cause).as("an R2dbcException in the cause chain").isNotNull();
        return ((R2dbcException) cause).getSqlState();
    }

    @Test
    @DisplayName("a tenant role reads only its own tenant's platform rows, and the outbox not at all (INSERT only)")
    void tenantRoleSeesOnlyItsPlatformRows() {
        writeRows("alpha");
        writeRows("beta");

        List<String> keys = inTransactionOf("alpha", databaseClient.sql("SELECT tenant_id FROM platform.idempotency_key")
                .map(row -> row.get("tenant_id", String.class)).all().collectList());
        Throwable outbox = catchThrowable(() -> inTransactionOf("alpha",
                databaseClient.sql("SELECT count(*) AS n FROM platform.outbox_event").map(row -> row.get("n", Long.class)).one()));

        assertThat(keys).containsExactly("alpha");
        assertThat(sqlState(outbox)).isEqualTo("42501");
    }

    @Test
    @DisplayName("a tenant cannot write another tenant's id: WITH CHECK refuses it (42501)")
    void tenantCannotWriteAnotherTenantsId() throws SQLException {
        Throwable outbox = catchThrowable(() -> inTransactionOf("alpha",
                databaseClient.sql("INSERT INTO platform.outbox_event (id, tenant_id, topic, event_key, headers)"
                        + " VALUES (:id, 'beta', 'meds.probe.v1', 'k', '{}'::jsonb)").bind("id", UUID.randomUUID())
                        .fetch().rowsUpdated()));
        Throwable key = catchThrowable(() -> inTransactionOf("alpha",
                databaseClient.sql("INSERT INTO platform.idempotency_key (tenant_id, scope, idem_key, fingerprint)"
                        + " VALUES ('beta', 'user-a', 'key-1', 'f')").fetch().rowsUpdated()));

        assertThat(sqlState(outbox)).isEqualTo("42501");
        assertThat(sqlState(key)).isEqualTo("42501");
        assertThat(asApp("SELECT count(*) FROM platform.outbox_event")).containsExactly("0");
    }

    @Test
    @DisplayName("the app login with no role (the relay, the cleanup jobs) sees every tenant's rows")
    void serviceJobsSeeAllRows() throws SQLException {
        writeRows("alpha");
        writeRows("beta");

        assertThat(asApp("SELECT tenant_id FROM platform.outbox_event ORDER BY tenant_id")).containsExactly("alpha", "beta");
        assertThat(asApp("SELECT tenant_id FROM platform.idempotency_key ORDER BY tenant_id")).containsExactly("alpha", "beta");
    }

    @Test
    @DisplayName("the purge runs as the app login on platform.idempotency_key and removes only the expired key of its tenant")
    void purgeRunsAsTheAppLogin() throws SQLException {
        try (Connection superuser = TenancySql.superuser(null); Statement statement = superuser.createStatement()) {
            statement.execute("INSERT INTO platform.idempotency_key (tenant_id, scope, idem_key, fingerprint, created_at) VALUES"
                    + " ('alpha', 'user-a', 'key-1', 'f', now() - interval '2 days'),"
                    + " ('beta', 'user-a', 'key-1', 'f', now())");
        }
        ConnectionFactory appFactory = ConnectionFactories.get(ConnectionFactoryOptions
                .parse(r2dbcUrl(AbstractIntegrationTest.POSTGRES.getDatabaseName())).mutate()
                .option(ConnectionFactoryOptions.USER, TenancySql.APP_LOGIN)
                .option(ConnectionFactoryOptions.PASSWORD, TenancySql.APP_PASSWORD).build());
        IdempotencyStore store = new IdempotencyStore(DatabaseClient.create(appFactory),
                new IdempotencyProperties(Duration.ofHours(24), Duration.ofMinutes(5), "platform.idempotency_key"),
                new StaticListableBeanFactory().getBeanProvider(DatabaseAliases.class));

        Integer purged = store.purgeExpired().block(WAIT);

        assertThat(purged).isEqualTo(1);
        assertThat(asApp("SELECT tenant_id FROM platform.idempotency_key")).containsExactly("beta");
    }

    @Test
    @DisplayName("a tenant_id of '' is refused (23514) on both tables, even where app.tenant exists but is empty")
    void emptyTenantIsRefused() throws SQLException {
        // Once a session has run SET LOCAL app.tenant, the setting stays defined as '' and current_setting returns it
        // instead of raising: the column's default then gives '' and the CHECK is what fails closed (R9).
        for (String insert : new String[] {
                "INSERT INTO platform.outbox_event (id, topic, event_key, headers) VALUES (gen_random_uuid(), 't', 'k', '{}'::jsonb)",
                "INSERT INTO platform.idempotency_key (scope, idem_key, fingerprint) VALUES ('user-a', 'key-1', 'f')"}) {
            try (Connection superuser = TenancySql.superuser(null); Statement statement = superuser.createStatement()) {
                superuser.setAutoCommit(false);
                statement.execute("SET LOCAL app.tenant = ''");
                Throwable failure = catchThrowable(() -> statement.execute(insert));
                assertThat(failure).isInstanceOf(SQLException.class);
                assertThat(((SQLException) failure).getSQLState()).isEqualTo("23514");
            }
        }
    }
}
