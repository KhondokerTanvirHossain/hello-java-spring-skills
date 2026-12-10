package com.elioo.appointment.integration.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.elioo.appointment.core.security.TenantContext;
import com.elioo.appointment.core.tenancy.TenantDirectory;
import com.elioo.appointment.integration.security.TestJwts;

/**
 * The tenant transaction (P51, R1): the contract's three first statements, the schema and the role they pick, and a
 * pooled connection that never carries a tenant to the next user. The reactive stack's test of the same name asks the
 * same questions and expects the same answers.
 */
@DisplayName("Tenant transaction")
@EnabledIf(value = "com.elioo.appointment.integration.TestTenancy#placesTenants",
        disabledReason = "The tenant data path: identity-only tenancy (isolation=rls) places no tenant (R20)")
@Import({TenantTransactionIntegrationTest.ProbeService.class, TenantTransactionIntegrationTest.ProbeRoute.class})
@TestPropertySource(properties = "elioo.tenancy.databases.shared-1.max-pool-size=2")
class TenantTransactionIntegrationTest extends AbstractTenancyIntegrationTest {

    /** A use case on the probe table: every method a transaction, reads read-only. */
    @TestComponent
    static class ProbeService {

        private final JdbcClient jdbc;

        ProbeService(JdbcClient jdbc) {
            this.jdbc = jdbc;
        }

        @Transactional
        public void insert(String label) {
            jdbc.sql("INSERT INTO tenant_probe (id, label) VALUES (:id, :label)")
                    .param("id", UUID.randomUUID())
                    .param("label", label)
                    .update();
        }

        @Transactional(readOnly = true)
        public List<String> labels() {
            return jdbc.sql("SELECT label FROM tenant_probe ORDER BY label").query(String.class).list();
        }

        @Transactional
        public Map<String, String> settings() {
            return settingsNow();
        }

        @Transactional(readOnly = true)
        public Map<String, String> readOnlySettings() {
            return settingsNow();
        }

        @Transactional(readOnly = true)
        public void insertReadOnly(String label) {
            insert(label);
        }

        private Map<String, String> settingsNow() {
            return jdbc.sql("""
                    SELECT current_setting('search_path') AS search_path, current_user AS role,
                           current_setting('app.tenant') AS tenant""")
                    .query((rs, row) -> Map.of("search_path", rs.getString("search_path"),
                            "role", rs.getString("role"), "tenant", rs.getString("tenant")))
                    .single();
        }
    }

    /** A tenant route that reads through the probe service. */
    @TestComponent
    @RestController
    static class ProbeRoute {

        private final ProbeService probe;

        ProbeRoute(ProbeService probe) {
            this.probe = probe;
        }

        @GetMapping(PROBE_ROUTE)
        List<String> probe() {
            return probe.labels();
        }
    }

    private static final String PROBE_ROUTE = "/api/v1/test/kit-a/tenant-transaction-probe";

    @Autowired
    private TenantDirectory directory;
    @Autowired
    private ProbeService probe;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private DataSource dataSource;
    @Autowired
    private PlatformTransactionManager transactions;

    private <T> T as(String tenant, java.util.function.Supplier<T> work) {
        try (TenantContext.Scope ignored = TenantContext.open(tenant)) {
            return work.get();
        }
    }

    private static String sqlState(Throwable failure) {
        Throwable cause = failure;
        while (cause != null && !(cause instanceof SQLException)) {
            cause = cause.getCause();
        }
        assertThat(cause).as("an SQLException in the cause chain").isNotNull();
        return ((SQLException) cause).getSQLState();
    }

    @Test
    @DisplayName("a tenant sees only its own rows")
    void tenantASeesOnlyItsRows() {
        as("alpha", () -> {
            probe.insert("a1");
            return null;
        });
        as("beta", () -> {
            probe.insert("b1");
            return null;
        });

        assertThat(as("alpha", probe::labels)).containsExactly("a1");
        assertThat(as("beta", probe::labels)).containsExactly("b1");
    }

    @Test
    @DisplayName("a query with a tenant but no transaction finds no tenant table: 42P01")
    void queryOutsideTenantTransactionFails() {
        Throwable failure = as("alpha", () -> catchThrowable(
                () -> jdbc.sql("SELECT * FROM tenant_probe").query(String.class).list()));

        assertThat(failure).isNotNull();
        assertThat(sqlState(failure)).isEqualTo("42P01");
    }

    @Test
    @DisplayName("a read-only transaction runs as the _ro role and cannot write")
    void readOnlyTransactionUsesRoRole() {
        assertThat(as("alpha", probe::readOnlySettings)).containsEntry("role", "t_alpha__" + CONTEXT + "_ro");

        Throwable failure = as("alpha", () -> catchThrowable(() -> probe.insertReadOnly("nope")));

        // The driver also opens the transaction READ ONLY, and Postgres refuses the write for that (25006) before it checks
        // the role's rights (42501); either way nothing is written. The role's own rights are the database roles' test.
        assertThat(failure).isNotNull();
        assertThat(sqlState(failure)).isIn("42501", "25006");
        assertThat(as("alpha", probe::labels)).isEmpty();
    }

    @Test
    @DisplayName("the first statements are the contract's three")
    void firstStatementsAreTheContractsThree() {
        Map<String, String> settings = as("alpha", probe::settings);

        assertThat(settings).containsEntry("search_path", "t_alpha, ref")
                .containsEntry("role", "t_alpha__" + CONTEXT + "_rw")
                .containsEntry("tenant", "alpha");
    }

    @Test
    @DisplayName("a slug with a dash gets an underscore schema and role, and its own name in app.tenant")
    void slugWithDashUsesUnderscoreSchemaAndDashedTenant() {
        Map<String, String> settings = as("north-clinic", probe::settings);

        assertThat(settings).containsEntry("search_path", "t_north_clinic, ref")
                .containsEntry("role", "t_north_clinic__" + CONTEXT + "_rw")
                .containsEntry("tenant", "north-clinic");
    }

    /** What one request saw: inside its transaction, then on the same connection once it had committed. */
    private record Seen(String tenant, String roleInside, String rowInside, String pathAfter, String roleAfter) { }

    @Test
    @DisplayName("a pooled connection carries no tenant to the next request")
    void pooledConnectionCarriesNoTenantToNextRequest() throws Exception {
        as("alpha", () -> {
            probe.insert("a1");
            return null;
        });
        as("beta", () -> {
            probe.insert("b1");
            return null;
        });
        TransactionTemplate template = new TransactionTemplate(transactions);
        ConcurrentLinkedQueue<Seen> seen = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 64; i++) {
                String tenant = i % 2 == 0 ? "alpha" : "beta";
                executor.submit(() -> {
                    try (TenantContext.Scope ignored = TenantContext.open(tenant)) {
                        String[] inside = new String[2];
                        String[] after = new String[2];
                        template.executeWithoutResult(status -> {
                            inside[0] = jdbc.sql("SELECT current_user").query(String.class).single();
                            inside[1] = jdbc.sql("SELECT label FROM tenant_probe").query(String.class).single();
                            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                                @Override
                                public void afterCommit() {
                                    Connection connection = DataSourceUtils.getConnection(dataSource);
                                    try (var statement = connection.createStatement()) {
                                        try (var rs = statement.executeQuery("SHOW search_path")) {
                                            rs.next();
                                            after[0] = rs.getString(1);
                                        }
                                        try (var rs = statement.executeQuery("SELECT current_user")) {
                                            rs.next();
                                            after[1] = rs.getString(1);
                                        }
                                    } catch (SQLException e) {
                                        throw new IllegalStateException(e.getSQLState());
                                    } finally {
                                        DataSourceUtils.releaseConnection(connection, dataSource);
                                    }
                                }
                            });
                        });
                        seen.add(new Seen(tenant, inside[0], inside[1], after[0], after[1]));
                    } catch (Throwable e) {
                        failures.add(e);
                    }
                });
            }
            executor.shutdown();
            assertThat(executor.awaitTermination(60, TimeUnit.SECONDS)).isTrue();
        }

        assertThat(failures).isEmpty();
        assertThat(seen).hasSize(64).allSatisfy(one -> {
            assertThat(one.roleInside()).isEqualTo("t_" + one.tenant() + "__" + CONTEXT + "_rw");
            assertThat(one.rowInside()).isEqualTo(one.tenant().equals("alpha") ? "a1" : "b1");
            assertThat(one.pathAfter()).isEqualTo("no_tenant");
            assertThat(one.roleAfter()).isEqualTo(TenancySql.APP_LOGIN);
        });
    }

    @Test
    @DisplayName("a tenant placed on a database this service does not hold answers 503 TENANT_NOT_READY with Retry-After")
    void unknownAliasIsNotReady() {
        directory.apply("stray", """
                {"id": "stray", "status": "active", "modes": ["organization"],
                 "identity": {"realm": null, "organizationId": null, "clientIds": []},
                 "hosts": [], "placements": {"%s": {"database": "shared-2", "schema": "t_stray"}},
                 "offboarding": {"exportRequired": false, "graceDays": 0, "dataRetentionDays": 0, "auditRetention": "with-data"},
                 "plan": "standard", "limits": {"requestsPerSecond": 10}, "updatedAt": "2026-12-08T09:00:00Z"}
                """.formatted(CONTEXT));

        restTestClient.get().uri(PROBE_ROUTE)
                .headers(headers -> headers.setBearerAuth(TestJwts.tenantToken("user-a", "stray", "organization", "KIT-A")))
                .exchange()
                .expectStatus().isEqualTo(503)
                .expectHeader().valueEquals("Retry-After", "5")
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("TENANT_NOT_READY");
    }

    @Test
    @DisplayName("changing the tenant inside a transaction is refused, never served from the first tenant's session")
    void tenantChangeInsideTransactionIsRefused() {
        as("beta", () -> {
            probe.insert("b1");
            return null;
        });
        TransactionTemplate template = new TransactionTemplate(transactions);

        Throwable failure = as("alpha", () -> catchThrowable(() -> template.executeWithoutResult(status -> {
            probe.labels();
            as("beta", probe::labels);
        })));

        assertThat(failure).isInstanceOf(IllegalTransactionStateException.class);
        // no tenant appearing in, or leaving, a tenant transaction either
        assertThat(as("alpha", () -> catchThrowable(() -> template.executeWithoutResult(
                status -> as(null, probe::labels))))).isInstanceOf(IllegalTransactionStateException.class);
        assertThat(catchThrowable(() -> template.executeWithoutResult(
                status -> as("alpha", probe::labels)))).isInstanceOf(IllegalTransactionStateException.class);
        // the same tenant joins as before
        List<String> joined = as("alpha", () -> template.execute(status -> probe.labels()));
        assertThat(joined).isEmpty();
    }
}
