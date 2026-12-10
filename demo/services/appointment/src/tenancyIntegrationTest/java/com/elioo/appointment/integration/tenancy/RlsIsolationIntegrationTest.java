package com.elioo.appointment.integration.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.test.context.TestPropertySource;

import com.elioo.appointment.core.migrate.MigrationPlan;
import com.elioo.appointment.core.migrate.SingleSchemaMigrationPlan;
import com.elioo.appointment.core.tenancy.TenantDatabases;
import com.elioo.appointment.core.tenancy.TenantDirectory;
import com.elioo.appointment.core.tenancy.TenantMigrationPlan;
import com.elioo.appointment.core.tenancy.TenantRoutingConnectionFactory;
import com.elioo.appointment.integration.AbstractIntegrationTest;
import com.elioo.appointment.integration.security.TestJwts;

/**
 * Identity-only tenancy (P51, R20, for P52): with {@code elioo.tenancy.isolation=rls} the service keeps the tenant
 * directory, readiness and admission, and has no placements: no pool per database, no routing
 * {@code ConnectionFactory}, no tenant transaction manager, and a migrate run applies the master changelog
 * ({@link SingleSchemaMigrationPlan}), not the tenant schemas. A tenant with no placement for this context is
 * admitted; an unknown tenant is still not ready (R3) and a suspended one still refused. The tenants come from the test
 * directory file. The servlet stack's test of the same name asks the same questions.
 *
 * <p>The settings are an identity-only service's (R20): no platform database, the service's own outbox and idempotency
 * tables. A service built with {@code isolation=rls} has them already; one built with {@code schema} runs this test too,
 * with the tenant data path's settings undone here, which {@code TenancyStartupCheck} would refuse with {@code rls}.
 */
@DisplayName("Identity-only tenancy (isolation=rls)")
@Import(TenantProbeRoute.class)
@TestPropertySource(properties = {
    "elioo.tenancy.isolation=rls",
    "elioo.tenancy.platform-database=",
    "elioo.messaging.outbox-table=appointment.outbox_event",
    "elioo.idempotency.table=appointment.idempotency_key",
    "elioo.tenancy.directory.source=file",
    "elioo.tenancy.directory.file=classpath:tenancy/test-tenants.json",
    "elioo.test.context=rls-isolation"
})
class RlsIsolationIntegrationTest extends AbstractIntegrationTest {

    private static final String TENANT_PATH = TenantProbeRoute.TENANT_PATH;

    /** A migrate run's settings: the class's own, as command-line arguments. */
    private static final Map<String, String> IDENTITY_ONLY = Map.of(
            "elioo.tenancy.isolation", "rls",
            "elioo.tenancy.platform-database", "",
            "elioo.messaging.outbox-table", "appointment.outbox_event",
            "elioo.idempotency.table", "appointment.idempotency_key",
            "elioo.tenancy.directory.source", "file",
            "elioo.tenancy.directory.file", "classpath:tenancy/test-tenants.json");

    @Autowired
    private ApplicationContext context;

    @Autowired
    private TenantDirectory directory;

    @BeforeEach
    void unplacedTenant() {
        directory.apply("unplaced", """
                {"id": "unplaced", "status": "active", "modes": ["organization"],
                 "identity": {"realm": null, "organizationId": null, "clientIds": []},
                 "hosts": [], "placements": {"another-context": {"database": "shared-1", "schema": "t_unplaced"}},
                 "offboarding": {"exportRequired": false, "graceDays": 0, "dataRetentionDays": 0, "auditRetention": "with-data"},
                 "plan": "standard", "limits": {"requestsPerSecond": 10}, "updatedAt": "2026-12-08T09:00:00Z"}
                """);
    }

    @Test
    @DisplayName("starts without placements: no tenant pools or routing; a migrate run's plan is the one-schema plan, which has nothing to watch")
    void rlsIsolationStartsWithoutPlacements() {
        assertThat(context.getBeanNamesForType(TenantDatabases.class)).as("tenant pools").isEmpty();
        assertThat(context.getBeanNamesForType(TenantRoutingConnectionFactory.class))
                .as("routing ConnectionFactory").isEmpty();
        assertThat(context.getBeanNamesForType(TenantMigrationPlan.class)).as("tenant migrate plan").isEmpty();

        // watch, not deploy: the plan is asked before anything is applied, so this holds in a service built with
        // isolation=schema too, whose master changelog the tenancy layer removed (deploy is the next test's).
        PlanRecorder recorder = new PlanRecorder();
        List<Integer> exits = new CopyOnWriteArrayList<>();
        SpringApplication application = MigrateRun.application(exits::add,
                started -> started.addApplicationListener(recorder));
        try (ConfigurableApplicationContext run = application.run(MigrateRun.arguments(
                Map.of(TenancySql.SHARED_ALIAS, TenancySql.databaseOf(TenancySql.SHARED_ALIAS)), List.of("127.0.0.1:1"),
                "watch", IDENTITY_ONLY))) {
            assertThat(run).isNotNull();
        }

        assertThat(recorder.plans).as("the migrate run's MigrationPlan")
                .containsExactly(SingleSchemaMigrationPlan.class);
        assertThat(recorder.tenantPlans).as("TenantMigrationPlan beans in the migrate run").containsExactly(0);
        assertThat(exits).as("watch with nothing to watch: a usage error, as without tenancy").containsExactly(2);
    }

    @Test
    @DisabledIf(value = "com.elioo.appointment.integration.TestTenancy#placesTenants",
            disabledReason = "A service that places tenants has no master changelog (the layer's REMOVES): deploy migrates its tenant schemas")
    @DisplayName("deploy applies the master changelog to a fresh database as the migrator's login and exits 0")
    void rlsDeployAppliesTheMasterChangelog() throws SQLException {
        String database = TenancySql.migratorDatabase("rls_deploy");
        List<Integer> exits = new CopyOnWriteArrayList<>();
        try (ConfigurableApplicationContext run = MigrateRun.application(exits::add, started -> { })
                .run(MigrateRun.arguments(Map.of(TenancySql.SHARED_ALIAS, database), List.of("127.0.0.1:1"), "deploy",
                        IDENTITY_ONLY))) {
            assertThat(run).isNotNull();
        }

        assertThat(exits).as("the deploy's exit").containsExactly(0);
        assertThat(TenancySql.appliedChangesets(database)).as("the changesets deploy applied")
                .isNotEmpty()
                .isEqualTo(TenancySql.appliedChangesets(TenancySql.databaseOf(TenancySql.SHARED_ALIAS)));
        assertThat(TenancySql.tableOwners(database, TenancySql.CONTEXT)).as("the service's tables and their owner")
                .containsEntry("idempotency_key", TenancySql.MIGRATOR_LOGIN)
                .containsEntry("outbox_event", TenancySql.MIGRATOR_LOGIN)
                .allSatisfy((table, owner) -> assertThat(owner).as(table).isEqualTo(TenancySql.MIGRATOR_LOGIN));
    }

    @Test
    @DisplayName("an active tenant with no placement for this context is admitted, and bound for the handler")
    void tenantWithoutPlacementIsAdmitted() {
        webTestClient.get().uri(TENANT_PATH)
                .headers(headers -> headers.setBearerAuth(
                        TestJwts.tenantToken("user-a", "unplaced", "organization", "KIT-A")))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.tenant").isEqualTo("unplaced");
    }

    @Test
    @DisplayName("a tenant the directory does not hold is still 503 TENANT_NOT_READY (R3)")
    void unknownTenantIsStillNotReady() {
        webTestClient.get().uri(TENANT_PATH)
                .headers(headers -> headers.setBearerAuth(
                        TestJwts.tenantToken("user-a", "ghost", "organization", "KIT-A")))
                .exchange()
                .expectStatus().isEqualTo(503)
                .expectHeader().valueEquals("Retry-After", "5")
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("TENANT_NOT_READY");
    }

    @Test
    @DisplayName("a suspended tenant is still 403 TENANT_SUSPENDED")
    void suspendedIsStill403() {
        webTestClient.get().uri(TENANT_PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.tenantToken("user-a", "gamma", "realm", "KIT-A")))
                .exchange()
                .expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("TENANT_SUSPENDED");
    }

    /** What the migrate run's context holds once refreshed: its plan's class and how many tenant plans it defines. */
    private static final class PlanRecorder implements ApplicationListener<ContextRefreshedEvent> {

        private final List<Class<?>> plans = new CopyOnWriteArrayList<>();
        private final List<Integer> tenantPlans = new CopyOnWriteArrayList<>();

        @Override
        public void onApplicationEvent(ContextRefreshedEvent event) {
            ApplicationContext refreshed = event.getApplicationContext();
            plans.add(refreshed.getBean(MigrationPlan.class).getClass());
            tenantPlans.add(refreshed.getBeanNamesForType(TenantMigrationPlan.class).length);
        }
    }
}
