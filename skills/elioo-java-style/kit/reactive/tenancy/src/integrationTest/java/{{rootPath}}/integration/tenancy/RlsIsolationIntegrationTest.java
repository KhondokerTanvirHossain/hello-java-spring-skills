package {{root}}.integration.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.test.context.TestPropertySource;

import {{root}}.core.migrate.MigrationPlan;
import {{root}}.core.migrate.SingleSchemaMigrationPlan;
import {{root}}.core.tenancy.TenantDatabases;
import {{root}}.core.tenancy.TenantDirectory;
import {{root}}.core.tenancy.TenantMigrationPlan;
import {{root}}.core.tenancy.TenantRoutingConnectionFactory;
import {{root}}.integration.AbstractIntegrationTest;
import {{root}}.integration.security.TestJwts;

/**
 * Identity-only tenancy (P51, R20, for P52): with {@code elioo.tenancy.isolation=rls} the service keeps the tenant
 * directory, readiness and admission, and has no placements: no pool per database, no routing
 * {@code ConnectionFactory}, no tenant transaction manager, and a migrate run applies the master changelog
 * ({@link SingleSchemaMigrationPlan}), not the tenant schemas. A tenant with no placement for this context is
 * admitted; an unknown tenant is still not ready (R3) and a suspended one still refused. The tenants come from the test
 * directory file. The servlet stack's test of the same name asks the same questions.
 */
@DisplayName("Identity-only tenancy (isolation=rls)")
@Import(TenantProbeRoute.class)
@TestPropertySource(properties = {
    "elioo.tenancy.isolation=rls",
    "elioo.tenancy.directory.source=file",
    "elioo.tenancy.directory.file=classpath:tenancy/test-tenants.json",
    "elioo.test.context=rls-isolation"
})
class RlsIsolationIntegrationTest extends AbstractIntegrationTest {

    private static final String TENANT_PATH = TenantProbeRoute.TENANT_PATH;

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
    @DisplayName("starts without placements: no tenant pools or routing; a migrate run's plan is the one-schema plan")
    void rlsIsolationStartsWithoutPlacements() throws SQLException {
        assertThat(context.getBeanNamesForType(TenantDatabases.class)).as("tenant pools").isEmpty();
        assertThat(context.getBeanNamesForType(TenantRoutingConnectionFactory.class))
                .as("routing ConnectionFactory").isEmpty();
        assertThat(context.getBeanNamesForType(TenantMigrationPlan.class)).as("tenant migrate plan").isEmpty();

        PlanRecorder recorder = new PlanRecorder();
        SpringApplication application = MigrateRun.application(exit -> { },
                started -> started.addApplicationListener(recorder));
        String database = TenancySql.freshDatabase("rls_migrate");
        try (ConfigurableApplicationContext run = application.run(MigrateRun.arguments(
                Map.of(TenancySql.SHARED_ALIAS, database), List.of("127.0.0.1:1"), "deploy", Map.of(
                        "elioo.tenancy.isolation", "rls",
                        "elioo.tenancy.directory.source", "file",
                        "elioo.tenancy.directory.file", "classpath:tenancy/test-tenants.json")))) {
            assertThat(run).isNotNull();
        }

        assertThat(recorder.plans).as("the migrate run's MigrationPlan")
                .containsExactly(SingleSchemaMigrationPlan.class);
        assertThat(recorder.tenantPlans).as("TenantMigrationPlan beans in the migrate run").containsExactly(0);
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
