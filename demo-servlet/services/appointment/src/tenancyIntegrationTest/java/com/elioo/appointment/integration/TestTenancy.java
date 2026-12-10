package com.elioo.appointment.integration;

import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.core.io.ClassPathResource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.elioo.appointment.core.migrate.MigrateProperties;
import com.elioo.appointment.core.tenancy.FileTenantSource;
import com.elioo.appointment.core.tenancy.TenancyProperties;
import com.elioo.appointment.core.tenancy.TenantDirectory;
import com.elioo.appointment.core.tenancy.TenantMigrationPlan;
import com.elioo.appointment.core.tenancy.TenantNames;
import com.elioo.appointment.core.tenancy.TenantSchemaMigrator;
import com.elioo.appointment.integration.tenancy.TenancySql;

/**
 * The tenancy layer's version of the seam (P51, R14, R13: it replaces the base kit's inert file). Every integration test
 * runs on the tenant data path, as a service with tenancy does:
 * <ul>
 *   <li>{@link #prepare}: the shared container's databases are made ready once, as a DBA, the registry and the migrator
 *       would: {@code shared-1} (the container's own) and {@code own-1} ({@code own_test}) bootstrapped, the test
 *       tenants provisioned, and the migrate plan deployed ({@code ref/} and {@code platform/} per database, the service's
 *       tenant changelog in every tenant schema). Liquibase never runs at start-up (R6).</li>
 *   <li>{@link #properties}: the tenant directory reads {@code tenancy/test-tenants.json} instead of
 *       {@code platform.tenant.v1} (readiness comes up from the file); both aliases point at their database as the app
 *       login, {@code app_<service>}; the migrator's login is {@code migrator_<service>}. The platform database stays
 *       {@code tenancy.properties}' ({@code shared-1}), so a test class may clear it with {@code @TestPropertySource}
 *       ({@code RlsIsolationIntegrationTest} does: dynamic properties would outrank it).</li>
 * </ul>
 * The tenants alpha, beta, north-clinic and delta (active), gamma (suspended) and omega (provisioning) exist for every
 * test. Dynamic properties outrank {@code tenancy.properties}.
 */
public final class TestTenancy {

    private static final String TENANTS = "tenancy/test-tenants.json";

    private TestTenancy() {
    }

    /**
     * The tenant {@code TestJwts.token} names when a test does not say: alpha, mode {@code organization}. Every existing
     * slice and kit test thereby reaches its tenant routes as an alpha caller (P51).
     */
    public static Optional<String> defaultTenant() {
        return Optional.of("alpha");
    }

    /**
     * Makes the databases of {@code postgres} ready for the tenant data path, however often it is asked: the shared
     * setup ({@link TenancySql#prepareTestTenants}, which provisions every test tenant the file places), then
     * {@link TenantMigrationPlan#deploy} through {@link TenantSchemaMigrator}, as the migrator. A deploy that does not
     * exit 0 fails the run: no test would mean anything on half a schema.
     */
    public static synchronized void prepare(PostgreSQLContainer postgres) {
        if (!postgres.isRunning()) {
            throw new IllegalStateException("The test container is not running");
        }
        try {
            TenancySql.prepareTestTenants();
        } catch (SQLException e) {
            throw new IllegalStateException("The test databases could not be prepared", e);
        }
        TenancyProperties tenancy = TenancySql.tenancy(Map.of(
                TenancySql.SHARED_ALIAS, TenancySql.databaseOf(TenancySql.SHARED_ALIAS),
                TenancySql.OWN_ALIAS, TenancySql.databaseOf(TenancySql.OWN_ALIAS)));
        TenantDirectory directory = new TenantDirectory();
        new FileTenantSource(new ClassPathResource(TENANTS), directory).start();
        MigrateProperties migrate = TenancySql.migrate(4);
        TenantSchemaMigrator migrator = new TenantSchemaMigrator(tenancy, migrate, TenancySql.SERVICE, Clock.systemUTC());
        int exit = new TenantMigrationPlan(migrator, directory, tenancy, migrate).deploy();
        if (exit != 0) {
            throw new IllegalStateException("Migrate deploy of the test databases exited " + exit);
        }
    }

    /**
     * The schemas {@code AbstractIntegrationTest} empties before each test: every schema the test tenants have in
     * {@code shared-1} (the database the container's superuser cleans), {@code platform}, and the service's own schema,
     * where the kit's own tests keep their probe tables.
     */
    public static List<String> schemasToClean(String defaultSchema) {
        List<String> schemas = new ArrayList<>();
        for (String slug : TenancySql.tenantsOf(TenancySql.SHARED_ALIAS)) {
            schemas.add(TenantNames.schema(slug));
        }
        schemas.add("platform");
        schemas.add(defaultSchema);
        return List.copyOf(schemas);
    }

    /**
     * The session settings of the tests' own data connection ({@code AbstractIntegrationTest.testData}): the default
     * tenant's schema first, then {@code ref} and {@code platform}, as its transactions see them, and {@code app.tenant}, so
     * a row a test puts in a platform table is the default tenant's. The connection is the container's superuser, so row
     * level security does not hide the other tenants' rows from a test that reads them.
     */
    public static Map<String, String> testDataSettings(String defaultSchema) {
        String tenant = defaultTenant().orElseThrow();
        Map<String, String> settings = new LinkedHashMap<>();
        settings.put("search_path", TenantNames.schema(tenant) + ",ref,platform");
        settings.put("app.tenant", tenant);
        return settings;
    }

    /**
     * Whether the service serves tenants: true here. A kit test that only makes sense on one schema is
     * {@code @DisabledIf} this, with its reason.
     */
    public static boolean servesTenants() {
        return defaultTenant().isPresent();
    }

    /**
     * Whether tenants are placed in schemas of their own, on the tenant data path ({@code isolation=schema}): true here.
     * A tenancy test about that path is {@code @EnabledIf} this, so it is skipped by a service with identity-only
     * tenancy (R20), which keeps the base kit's seam.
     */
    public static boolean placesTenants() {
        return true;
    }

    /** Called by {@code AbstractIntegrationTest}'s dynamic properties. */
    public static void properties(DynamicPropertyRegistry registry) {
        registry.add("elioo.tenancy.directory.source", () -> "file");
        registry.add("elioo.tenancy.directory.file", () -> "classpath:" + TENANTS);
        for (String alias : List.of(TenancySql.SHARED_ALIAS, TenancySql.OWN_ALIAS)) {
            String prefix = "elioo.tenancy.databases." + alias + ".";
            registry.add(prefix + "jdbc-url", () -> TenancySql.jdbcUrl(TenancySql.databaseOf(alias)));
            registry.add(prefix + "r2dbc-url", () -> TenancySql.r2dbcUrl(TenancySql.databaseOf(alias)));
            registry.add(prefix + "username", () -> TenancySql.APP_LOGIN);
            registry.add(prefix + "password", () -> TenancySql.APP_PASSWORD);
        }
        registry.add("elioo.migrate.username", () -> TenancySql.MIGRATOR_LOGIN);
        registry.add("elioo.migrate.password", () -> TenancySql.MIGRATOR_PASSWORD);
    }
}
