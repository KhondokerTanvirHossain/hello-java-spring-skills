package {{root}}.integration.tenancy;

import java.sql.SQLException;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import {{root}}.integration.AbstractIntegrationTest;

/**
 * Base of the tests that run on the tenant data path (P51): one pool per database, the tenant transaction. The shared
 * container holds two databases, the container's own as {@code shared-1} and {@code own_test} as {@code own-1}; both
 * are bootstrapped and the tenants alpha, beta and north-clinic (shared) and delta (own) provisioned, each with
 * {@code tenant_probe(id uuid primary key, label text)} (see {@link TenancySql#prepareTestTenants}, idempotent and
 * shared). The service connects as its app login to both. Liquibase keeps its own login: the tenant-aware migrator
 * comes later, so the service's own tables are still created as before.
 *
 * <p>Pool sizes are test properties, so a class may state its own with {@code @TestPropertySource}.
 */
@TestPropertySource(properties = {
    "elioo.tenancy.databases.shared-1.max-pool-size=4",
    "elioo.tenancy.databases.own-1.max-pool-size=2",
    "spring.datasource.hikari.connection-timeout=3000"
})
public abstract class AbstractTenancyIntegrationTest extends AbstractIntegrationTest {

    /** The service's context, in tenant role names. */
    protected static final String CONTEXT = TenancySql.CONTEXT;

    @DynamicPropertySource
    static void tenancyDatabases(DynamicPropertyRegistry registry) throws SQLException {
        TenancySql.prepareTestTenants();
        registry.add("elioo.tenancy.platform-database", () -> TenancySql.SHARED_ALIAS);
        for (String alias : new String[] {TenancySql.SHARED_ALIAS, TenancySql.OWN_ALIAS}) {
            String prefix = "elioo.tenancy.databases." + alias + ".";
            registry.add(prefix + "jdbc-url", () -> TenancySql.jdbcUrl(TenancySql.databaseOf(alias)));
            registry.add(prefix + "username", () -> TenancySql.APP_LOGIN);
            registry.add(prefix + "password", () -> TenancySql.APP_PASSWORD);
        }
        // Liquibase is not the app login's: it runs as the container's own user, as it does without tenancy.
        registry.add("spring.liquibase.url", POSTGRES::getJdbcUrl);
        registry.add("spring.liquibase.user", POSTGRES::getUsername);
        registry.add("spring.liquibase.password", POSTGRES::getPassword);
    }

    @BeforeEach
    void emptyProbeTables() throws SQLException {
        TenancySql.emptyProbeTables();
    }
}
