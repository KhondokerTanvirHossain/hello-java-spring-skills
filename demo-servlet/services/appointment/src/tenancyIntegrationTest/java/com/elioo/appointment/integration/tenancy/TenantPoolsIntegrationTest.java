package com.elioo.appointment.integration.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

import javax.sql.DataSource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.elioo.appointment.core.security.TenantContext;
import com.elioo.appointment.core.tenancy.TenantDatabases;
import com.elioo.appointment.integration.security.TestJwts;
import com.zaxxer.hikari.HikariDataSource;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * One pool per database (P51, P36, P38): a tenant placed in its own database runs there, through its own pool; that
 * database being down answers 500 DATABASE_ERROR for its tenants only; work with no tenant runs on the platform
 * database. The reactive stack's test of the same name asks the same questions and expects the same answers.
 */
@DisplayName("Tenant pools")
@EnabledIf(value = "com.elioo.appointment.integration.TestTenancy#placesTenants",
        disabledReason = "The tenant data path: identity-only tenancy (isolation=rls) places no tenant (R20)")
@Import({TenantPoolsIntegrationTest.DatabaseRoute.class, TenantPoolsIntegrationTest.DatabaseService.class})
@TestPropertySource(properties = "spring.datasource.hikari.connection-timeout=1000")
@DirtiesContext
class TenantPoolsIntegrationTest extends AbstractTenancyIntegrationTest {

    private static final String ROUTE = "/api/v1/test/kit-a/tenant-database";

    /** A use case that says which database its transaction runs on. */
    @TestComponent
    static class DatabaseService {

        private final JdbcClient jdbc;

        DatabaseService(JdbcClient jdbc) {
            this.jdbc = jdbc;
        }

        @Transactional(readOnly = true)
        public String database() {
            return jdbc.sql("SELECT current_database()").query(String.class).single();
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
        String database() {
            return service.database();
        }
    }

    @Autowired
    private MeterRegistry meters;
    @Autowired
    private DatabaseService service;
    @Autowired
    private JdbcClient jdbc;
    @Autowired
    private TenantDatabases databases;
    @Autowired
    private DataSource dataSource;

    @Test
    @DisplayName("a tenant placed in its own database runs there, through that database's pool")
    void ownDatabaseTenantUsesItsOwnPool() {
        String database;
        try (TenantContext.Scope ignored = TenantContext.open("delta")) {
            database = service.database();
        }

        assertThat(database).isEqualTo(TenancySql.OWN_DATABASE);
        assertThat(databases.aliases()).containsExactlyInAnyOrder(TenancySql.SHARED_ALIAS, TenancySql.OWN_ALIAS);
        Map<Object, DataSource> pools = ((AbstractRoutingDataSource) dataSource).getResolvedDataSources();
        HikariDataSource own = (HikariDataSource) pools.get(TenancySql.OWN_ALIAS);
        HikariDataSource shared = (HikariDataSource) pools.get(TenancySql.SHARED_ALIAS);
        assertThat(own.getPoolName()).isEqualTo("elioo-db-own-1");
        assertThat(own.getMaximumPoolSize()).isEqualTo(2);
        assertThat(own.getHikariPoolMXBean().getTotalConnections()).isPositive();
        assertThat(shared.getPoolName()).isEqualTo("elioo-db-shared-1");
        assertThat(shared.getMaximumPoolSize()).isEqualTo(4);
    }

    private RestTestClient.ResponseSpec call(String tenant) {
        return restTestClient.get().uri(ROUTE)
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
        String database = jdbc.sql("SELECT current_database()").query(String.class).single();

        assertThat(database).isEqualTo(POSTGRES.getDatabaseName());
    }

    @Test
    @DisplayName("callOn runs a job on the named database with no tenant")
    void callOnRunsOnTheNamedDatabase() {
        String database = TenantDatabases.callOn(TenancySql.OWN_ALIAS,
                () -> jdbc.sql("SELECT current_database()").query(String.class).single());

        assertThat(database).isEqualTo(TenancySql.OWN_DATABASE);
    }

    @Test
    @DisplayName("every database's pool has its meters, named elioo-db-<alias>, sized as its alias says")
    void everyDatabasePoolHasMeters() {
        assertThat(meters.find("hikaricp.connections.max").tag("pool", "elioo-db-" + TenancySql.SHARED_ALIAS).gauge())
                .as("shared-1's pool meter").isNotNull()
                .extracting(gauge -> gauge.value()).isEqualTo(4.0);
        assertThat(meters.find("hikaricp.connections.max").tag("pool", "elioo-db-" + TenancySql.OWN_ALIAS).gauge())
                .as("own-1's pool meter").isNotNull()
                .extracting(gauge -> gauge.value()).isEqualTo(2.0);
    }
}
