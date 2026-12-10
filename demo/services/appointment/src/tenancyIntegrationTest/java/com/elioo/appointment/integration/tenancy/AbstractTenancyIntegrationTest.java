package com.elioo.appointment.integration.tenancy;

import java.sql.SQLException;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.test.context.TestPropertySource;

import com.elioo.appointment.integration.AbstractIntegrationTest;

/**
 * Base of the tests that run on the tenant data path (P51): one pool per database, the tenant transaction. Every
 * integration test already runs there ({@code TestTenancy}): the shared container holds two databases, the container's
 * own as {@code shared-1} and {@code own_test} as {@code own-1}, both bootstrapped and migrated, with the tenants alpha,
 * beta, north-clinic, gamma and omega (shared) and delta (own) provisioned, each with
 * {@code tenant_probe(id uuid primary key, label text)} (see {@link TenancySql#prepareTestTenants}); the service
 * connects to both as its app login. This base adds small pools and empties the probe tables.
 *
 * <p>Pool sizes are test properties, so a class may state its own with {@code @TestPropertySource}. Every test on this
 * base is about the tenant data path, so it is {@code @EnabledIf} {@code TestTenancy#placesTenants}: a service with
 * identity-only tenancy (R20) skips it.
 */
@TestPropertySource(properties = {
    "elioo.tenancy.databases.shared-1.max-pool-size=4",
    "elioo.tenancy.databases.own-1.max-pool-size=2",
    "spring.r2dbc.pool.max-acquire-time=3000"
})
public abstract class AbstractTenancyIntegrationTest extends AbstractIntegrationTest {

    /** The service's context, in tenant role names. */
    protected static final String CONTEXT = TenancySql.CONTEXT;

    /** The R2DBC URL of a database on the container. */
    protected static String r2dbcUrl(String database) {
        return TenancySql.r2dbcUrl(database);
    }

    @BeforeEach
    void emptyProbeTables() throws SQLException {
        TenancySql.emptyProbeTables();
    }
}
