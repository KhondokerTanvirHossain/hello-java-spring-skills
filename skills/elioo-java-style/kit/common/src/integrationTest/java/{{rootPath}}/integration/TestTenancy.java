package {{root}}.integration;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The seam through which a tenancy service's integration tests reach tenants (P51, R14). The base kit's is inert: a
 * service without tenancy has none to register. The tenancy layer replaces this file with one that points the
 * tenant directory at a file ({@code tenancy/test-tenants.json}), so no test needs a broker to be ready, and puts
 * every test on the tenant data path: tenant schemas made by the migrator, the app login, tenant transactions.
 */
public final class TestTenancy {

    private TestTenancy() {
    }

    /**
     * The tenant the test tokens name when a test does not say ({@code TestJwts.token}); empty without tenancy, so a
     * service without it sends no tenant claim.
     */
    public static Optional<String> defaultTenant() {
        return Optional.empty();
    }

    /**
     * Called once by {@code AbstractIntegrationTest}, after the container started; without tenancy Liquibase makes the
     * schema at start-up, so there is nothing to prepare.
     */
    public static void prepare(PostgreSQLContainer postgres) {
    }

    /** The schemas {@code AbstractIntegrationTest} empties before each test: the service's own, without tenancy. */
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
     * Whether the service serves tenants: a test that only makes sense on one schema is {@code @DisabledIf} this, with
     * its reason. False without tenancy.
     */
    public static boolean servesTenants() {
        return defaultTenant().isPresent();
    }

    /** Called by {@code AbstractIntegrationTest}'s dynamic properties; registers nothing without tenancy. */
    public static void properties(DynamicPropertyRegistry registry) {
    }
}
