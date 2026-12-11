package com.elioo.appointment.integration.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.context.annotation.Import;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.elioo.appointment.core.security.TenantContext;
import com.elioo.appointment.core.tenancy.TenantDatabases;
import com.elioo.appointment.integration.security.TestJwts;

import io.micrometer.core.instrument.MeterRegistry;
import io.r2dbc.pool.PoolMetrics;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/**
 * One pool per database (P51, P36, P38): a tenant placed in its own database runs there, through its own pool; that
 * database being down answers 500 DATABASE_ERROR for its tenants only; work with no tenant runs on the platform
 * database. The servlet stack's test of the same name asks the same questions and expects the same answers.
 */
@DisplayName("Tenant pools")
@EnabledIf(value = "com.elioo.appointment.integration.TestTenancy#placesTenants",
        disabledReason = "The tenant data path: identity-only tenancy (isolation=rls) places no tenant (R20)")
@Import({TenantPoolsIntegrationTest.DatabaseRoute.class, TenantPoolsIntegrationTest.DatabaseService.class})
@TestPropertySource(properties = "spring.r2dbc.pool.max-acquire-time=1000")
@DirtiesContext
class TenantPoolsIntegrationTest extends AbstractTenancyIntegrationTest {

    private static final String ROUTE = "/api/v1/test/kit-a/tenant-database";

    /** A use case that says which database its transaction runs on. */
    @TestComponent
    static class DatabaseService {

        private final DatabaseClient db;

        DatabaseService(DatabaseClient db) {
            this.db = db;
        }

        @Transactional(readOnly = true)
        public Mono<String> database() {
            return currentDatabase(db);
        }
    }

    /** A tenant route that answers with the database the caller's tenant runs on. */
    @TestComponent
    @RestController
    static class DatabaseRoute {

        private final DatabaseService service;

        DatabaseRoute(DatabaseService service) {
            this.service = service;
        }

        @GetMapping(ROUTE)
        Mono<String> database() {
            return service.database();
        }
    }

    @Autowired
    private MeterRegistry meters;
    @Autowired
    private DatabaseService service;
    @Autowired
    private TenantDatabases databases;

    private static Mono<String> currentDatabase(DatabaseClient db) {
        return db.sql("SELECT current_database() AS name").map(row -> row.get("name", String.class)).one();
    }

    @Test
    @DisplayName("a tenant placed in its own database runs there, through that database's pool")
    void ownDatabaseTenantUsesItsOwnPool() {
        StepVerifier.create(service.database().contextWrite(TenantContext.with("delta")))
                .expectNext(TenancySql.OWN_DATABASE)
                .verifyComplete();

        assertThat(databases.aliases()).containsExactlyInAnyOrder(TenancySql.SHARED_ALIAS, TenancySql.OWN_ALIAS);
        PoolMetrics own = databases.metrics(TenancySql.OWN_ALIAS).orElseThrow();
        PoolMetrics shared = databases.metrics(TenancySql.SHARED_ALIAS).orElseThrow();
        assertThat(own.getMaxAllocatedSize()).isEqualTo(2);
        assertThat(own.allocatedSize()).isPositive();
        assertThat(shared.getMaxAllocatedSize()).isEqualTo(4);
    }

    private WebTestClient.ResponseSpec call(String tenant) {
        return webTestClient.get().uri(ROUTE)
                .headers(headers -> headers.setBearerAuth(TestJwts.tenantToken("user-a", tenant, "organization", "KIT-A")))
                .exchange();
    }

    private static void allowConnections(boolean allowed) throws SQLException {
        try (Connection admin = TenancySql.superuser(null); Statement statement = admin.createStatement()) {
            statement.execute("ALTER DATABASE " + TenancySql.OWN_DATABASE + " ALLOW_CONNECTIONS " + allowed);
            if (!allowed) {
                statement.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '"
                        + TenancySql.OWN_DATABASE + "'");
            }
        }
    }

    @Test
    @DisplayName("a tenant whose own database is down answers 500 DATABASE_ERROR and the others are untouched")
    void ownDatabaseDownAffectsOnlyThatTenant() throws SQLException {
        call("delta").expectStatus().isOk();
        allowConnections(false);
        try {
            call("delta").expectStatus().isEqualTo(500)
                    .expectBody()
                    .jsonPath("$.error.code").isEqualTo("DATABASE_ERROR");
            call("alpha").expectStatus().isOk();
        } finally {
            allowConnections(true);
        }
    }

    @Test
    @DisplayName("work with no tenant runs on the platform database")
    void platformWorkRunsOnThePlatformDatabase() {
        StepVerifier.create(currentDatabase(databaseClient))
                .expectNext(POSTGRES.getDatabaseName())
                .verifyComplete();
    }

    @Test
    @DisplayName("TenantDatabases.on runs a job on the named database with no tenant")
    void callOnRunsOnTheNamedDatabase() {
        StepVerifier.create(currentDatabase(databaseClient).contextWrite(TenantDatabases.on(TenancySql.OWN_ALIAS)))
                .expectNext(TenancySql.OWN_DATABASE)
                .verifyComplete();
    }

    @Test
    @DisplayName("every database's pool has its meters, named elioo-db-<alias>, sized as its alias says")
    void everyDatabasePoolHasMeters() {
        assertThat(meters.find("r2dbc.pool.max.allocated").tag("name", "elioo-db-" + TenancySql.SHARED_ALIAS).gauge())
                .as("shared-1's pool meter").isNotNull()
                .extracting(gauge -> gauge.value()).isEqualTo(4.0);
        assertThat(meters.find("r2dbc.pool.max.allocated").tag("name", "elioo-db-" + TenancySql.OWN_ALIAS).gauge())
                .as("own-1's pool meter").isNotNull()
                .extracting(gauge -> gauge.value()).isEqualTo(2.0);
    }
}
