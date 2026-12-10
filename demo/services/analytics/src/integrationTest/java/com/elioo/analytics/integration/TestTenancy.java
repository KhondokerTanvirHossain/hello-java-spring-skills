package com.elioo.analytics.integration;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.elioo.analytics.core.config.TenancyFile;
import com.elioo.analytics.core.migrate.ChangelogRunner;

/**
 * The seam through which a tenancy service's integration tests reach tenants (P51, R14). The base kit's serves a
 * service without tenancy, where it is inert: there are no tenants to register. The tenancy layer replaces this file
 * with one that points the tenant directory at a file ({@code tenancy/test-tenants.json}), so no test needs a broker to
 * be ready, and puts every test on the tenant data path: tenant schemas made by the migrator, the app login, tenant
 * transactions.
 *
 * <p>A service with identity-only tenancy imports the tenancy layer but keeps this file: its {@code tenancy.properties}
 * defaults the isolation to {@code rls} (R20, {@link TenancyFile}). Here the tenant directory is then the same file, the
 * test tokens name {@code alpha}, and the master changelog is applied to the service's schema before the tests start, as
 * {@code --elioo.migrate=deploy} does before the service starts (Liquibase never runs at start-up with tenancy, R6).
 * Rows stay in the service's own schema, with its own pool and transactions. A {@code tenancy.properties} that defaults
 * to {@code schema} with this file in place is a service copied without the layer's seam: every integration test fails,
 * saying so.
 */
public final class TestTenancy {

    /** Whether the service serves tenants by identity only: its tenancy.properties defaults to rls (R20). */
    private static final boolean IDENTITY_ONLY = identityOnly();
    private static final String TENANTS = "tenancy/test-tenants.json";
    private static final String MASTER_CHANGELOG = "db/changelog/db.changelog-master.yaml";

    private TestTenancy() {
    }

    /** False without tenancy; true with identity-only tenancy; a service that places tenants has the layer's seam. */
    private static boolean identityOnly() {
        String isolation = TenancyFile.isolation().orElse(null);
        if (isolation == null) {
            return false;
        }
        if (!"rls".equals(isolation)) {
            throw new IllegalStateException("tenancy.properties defaults elioo.tenancy.isolation to " + isolation
                    + ", but the integration tests have the base kit's TestTenancy, which serves no tenant data path:"
                    + " a service that places tenants copies the tenancy layer's TestTenancy over it (the layer's"
                    + " REPLACES); one with identity-only tenancy defaults the isolation to rls (kit/README.md)");
        }
        return true;
    }

    /**
     * The tenant the test tokens name when a test does not say ({@code TestJwts.token}); empty without tenancy, so a
     * service without it sends no tenant claim. With identity-only tenancy, alpha (an active tenant of the test file).
     */
    public static Optional<String> defaultTenant() {
        return IDENTITY_ONLY ? Optional.of("alpha") : Optional.empty();
    }

    /**
     * Called once by {@code AbstractIntegrationTest}, after the container started; without tenancy Liquibase makes the
     * schema at start-up, so there is nothing to prepare. With identity-only tenancy the master changelog is applied here,
     * once per run (Liquibase skips what it has applied).
     */
    public static synchronized void prepare(PostgreSQLContainer postgres) {
        if (!IDENTITY_ONLY) {
            return;
        }
        try (Connection connection = DriverManager.getConnection(postgres.getJdbcUrl(), "migrator_analytics",
                "migrator_analytics")) {
            ChangelogRunner.update(connection, MASTER_CHANGELOG, null, null, Duration.ofMinutes(1));
        } catch (SQLException e) {
            throw new IllegalStateException("The master changelog could not be applied to the test database", e);
        }
    }

    /** The schemas {@code AbstractIntegrationTest} empties before each test: the service's own. */
    public static List<String> schemasToClean(String defaultSchema) {
        return List.of(defaultSchema);
    }

    /**
     * The session settings of the tests' own data connection ({@code AbstractIntegrationTest.testData}): the service's
     * schema is its search path, so a test seeds and reads rows where the service's code finds them.
     */
    public static Map<String, String> testDataSettings(String defaultSchema) {
        return Map.of("search_path", defaultSchema);
    }

    /**
     * Whether the service serves tenants: a test that only makes sense without tenancy is {@code @DisabledIf} this, with
     * its reason. False without tenancy; true with identity-only tenancy.
     */
    public static boolean servesTenants() {
        return defaultTenant().isPresent();
    }

    /**
     * Whether tenants are placed in schemas of their own, on the tenant data path ({@code isolation=schema}): a tenancy
     * test about that path is {@code @EnabledIf} this. False here, with or without identity-only tenancy.
     */
    public static boolean placesTenants() {
        return false;
    }

    /**
     * Called by {@code AbstractIntegrationTest}'s dynamic properties; registers nothing without tenancy. With
     * identity-only tenancy the tenant directory reads the test file. The kit's pool tests also size the tenant data
     * path's {@code shared-1} pool ({@code elioo.tenancy.databases.shared-1.max-pool-size}), which identity-only tenancy
     * never opens: the alias is completed here (the container, one connection), only so that every context binds.
     */
    public static void properties(DynamicPropertyRegistry registry) {
        if (IDENTITY_ONLY) {
            registry.add("elioo.tenancy.directory.source", () -> "file");
            registry.add("elioo.tenancy.directory.file", () -> "classpath:" + TENANTS);
            registry.add("elioo.tenancy.databases.shared-1.jdbc-url", AbstractIntegrationTest.POSTGRES::getJdbcUrl);
            registry.add("elioo.tenancy.databases.shared-1.username", AbstractIntegrationTest.POSTGRES::getUsername);
            registry.add("elioo.tenancy.databases.shared-1.max-pool-size", () -> "1");
        }
    }
}
