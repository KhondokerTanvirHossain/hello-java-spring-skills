package com.elioo.appointment.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.elioo.appointment.core.security.TenantContext;
import com.elioo.appointment.integration.security.TestJwts;
import com.elioo.appointment.integration.security.TestPublicRoute;
import com.elioo.appointment.integration.security.TestSecurityConfig;

import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactoryOptions;
import io.r2dbc.spi.Option;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Base for integration tests (GUIDE §11): one Postgres container for the whole run, WebTestClient
 * on a random port, outside services replaced by test configs.
 *
 * <p>Tokens are real and signed ({@code TestJwts}); {@link TestSecurityConfig} verifies them with
 * the test key. Add {@code @Import} of the test configurations that replace other outside
 * services (notification sender) on this class.
 *
 * <p>Tests trace as production does ({@code @AutoConfigureTracing}): spans, trace ids and the W3C
 * headers are real; only the network export to a Collector is off. The export switches are a
 * {@code @TestPropertySource}, not a dynamic property, so a subclass's own
 * {@code @DynamicPropertySource} can turn them back on (the telemetry export test does): dynamic
 * properties outrank these, while the base's dynamic properties are registered after a subclass's
 * and would win.
 *
 * <p>The server listens on 127.0.0.1 only ({@code server.address}), where the client reaches it. On
 * the wildcard address, port 0 can be a port another process already holds on 127.0.0.1 (the OS
 * lets both bind), and every request to localhost then reaches that process instead.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
@AutoConfigureWebTestClient(timeout = "30000")
@ActiveProfiles({"test", "integration"})
@Import({TestSecurityConfig.class, TestPublicRoute.class})
@AutoConfigureTracing
@TestPropertySource(properties = {
    "management.tracing.export.otlp.enabled=false",
    "management.otlp.metrics.export.enabled=false"
})
// The service audits (messaging.properties), and audit refuses to start without messaging: every context runs with it
// on. The relay is off, so no test needs a broker unless it extends the messaging base. A second @TestPropertySource
// (the annotation repeats), so the kit's own block above stays as the kit has it.
@TestPropertySource(properties = {
    "elioo.messaging.enabled=true",
    "elioo.messaging.relay.enabled=false"
})
public abstract class AbstractIntegrationTest {

    /** The service's schema; cleanup sweeps every base table in it (and, with tenancy, in the tenant schemas). */
    protected static final String SCHEMA = "appointment";

    // Singleton container: started once, shared by every subclass. Public: the migrate test makes its
    // own databases on it. A test may pause it to take the database away for a while, and unpauses it
    // in a finally block.
    public static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("appointment_test")
            .withUsername("test")
            .withPassword("test");

    static {
        POSTGRES.start();
        // The tenancy layer makes the tenant schemas here, as the migrator does; without tenancy Liquibase makes the
        // schema at start-up (P51, R14).
        TestTenancy.prepare(POSTGRES);
    }

    @Autowired
    protected WebTestClient webTestClient;

    @Autowired
    protected DatabaseClient databaseClient;

    /**
     * The tests' own connection for seeding rows and reading them back, as the container's superuser and never the
     * application's pool: it joins none of the service's transactions. Its session works where the default caller's
     * requests work ({@code TestTenancy.testDataSettings}): the service's schema without tenancy, the default tenant's
     * schema with it, where the app login reaches tables only inside that tenant's transaction.
     */
    protected final DatabaseClient testData = testDataClient();

    @Autowired
    private ReactiveTransactionManager transactionManager;

    /** A client on the tests' own connection, as {@link #testData}: for a static {@code @BeforeAll} or {@code @AfterAll}. */
    protected static DatabaseClient testDataClient() {
        return DatabaseClient.create(ConnectionFactories.get(
                ConnectionFactoryOptions.parse(String.format("r2dbc:postgresql://%s:%d/%s", POSTGRES.getHost(),
                                POSTGRES.getMappedPort(5432), POSTGRES.getDatabaseName())).mutate()
                        .option(ConnectionFactoryOptions.USER, POSTGRES.getUsername())
                        .option(ConnectionFactoryOptions.PASSWORD, POSTGRES.getPassword())
                        .option(Option.<Map<String, String>>valueOf("options"), TestTenancy.testDataSettings(SCHEMA))
                        .build()));
    }

    /** Roles only the kit's own security tests use; never a service's real role. */
    public static final List<String> KIT_TEST_ROLES = List.of("kit-a", "kit-b");

    /** The service's own roles, as {@code application.properties} lists them. */
    public static List<String> serviceRoles() {
        try {
            String roles = PropertiesLoaderUtils.loadProperties(new ClassPathResource("application.properties"))
                    .getProperty("elioo.security.roles", "");
            return Arrays.stream(roles.split(",")).map(String::strip).filter(role -> !role.isEmpty()).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * The bean, called as the default caller's request would call it: with tenancy each {@code Mono} or {@code Flux} it
     * returns runs in the default tenant's transaction (its schema and role, P51), as only a transaction reaches a
     * tenant's tables; without tenancy the bean itself. For a test that calls an adapter or a repository directly, not
     * through a route.
     */
    @SuppressWarnings("unchecked")
    protected <T> T inDefaultTenant(T bean, Class<T> type) {
        Optional<String> tenant = TestTenancy.defaultTenant();
        if (tenant.isEmpty()) {
            return bean;
        }
        TransactionalOperator transaction = TransactionalOperator.create(transactionManager);
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
            Object result;
            try {
                result = method.invoke(bean, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
            if (result instanceof Mono<?> mono) {
                return transaction.transactional(mono).contextWrite(TenantContext.with(tenant.get()));
            }
            if (result instanceof Flux<?> flux) {
                return transaction.transactional(flux).contextWrite(TenantContext.with(tenant.get()));
            }
            return result;
        });
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.r2dbc.url", () -> String.format("r2dbc:postgresql://%s:%d/%s",
                POSTGRES.getHost(), POSTGRES.getMappedPort(5432), POSTGRES.getDatabaseName()));
        registry.add("spring.r2dbc.username", POSTGRES::getUsername);
        registry.add("spring.r2dbc.password", POSTGRES::getPassword);
        // Each test context the run caches (one per distinct configuration) keeps its own pool, and
        // the one container takes 100 connections in all: a context opens only the connections it
        // uses, not R2DBC's ten up front. The pool's maximum stays the service's own.
        registry.add("spring.r2dbc.pool.initial-size", () -> "1");
        registry.add("spring.liquibase.url", POSTGRES::getJdbcUrl);
        registry.add("spring.liquibase.user", POSTGRES::getUsername);
        registry.add("spring.liquibase.password", POSTGRES::getPassword);
        registry.add("spring.security.oauth2.resourceserver.jwt.audiences", () -> TestJwts.AUDIENCE);
        // The service's own roles, from application.properties, plus two roles only the kit's own
        // tests use: a slice route under a role the service forgot to list still fails to start here.
        registry.add("elioo.security.roles", () -> String.join(",", serviceRoles()) + "," + String.join(",", KIT_TEST_ROLES));
        // The tenancy layer points the tenant directory at a file here; without tenancy this registers nothing (P51, R14).
        TestTenancy.properties(registry);
    }

    /**
     * Empties every base table of each schema {@code TestTenancy.schemasToClean} names (the service's own without
     * tenancy), read from information_schema, so a table added by a later changeset is never missed (P7). It works
     * through a connection of its own, as the container's superuser, never the application's pool: with tenancy the
     * app login reaches a tenant's tables only inside that tenant's transaction. Each schema must exist: a misspelt
     * SCHEMA would otherwise sweep nothing and pass for the wrong reason. An existing schema with no tables (a new
     * project before its first slice) has nothing to clean.
     */
    @BeforeEach
    void cleanDatabase() throws SQLException {
        try (Connection superuser = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword())) {
            List<String> tables = new ArrayList<>();
            for (String schema : TestTenancy.schemasToClean(SCHEMA)) {
                assertThat(count(superuser, "SELECT count(*) FROM information_schema.schemata WHERE schema_name = ?", schema))
                        .as("schema " + schema + " exists").isEqualTo(1L);
                try (PreparedStatement query = superuser.prepareStatement("""
                        SELECT table_name FROM information_schema.tables
                        WHERE table_schema = ? AND table_type = 'BASE TABLE'
                          AND table_name NOT LIKE 'databasechangelog%'
                        """)) {
                    query.setString(1, schema);
                    try (ResultSet rows = query.executeQuery()) {
                        while (rows.next()) {
                            tables.add(schema + "." + rows.getString(1));
                        }
                    }
                }
            }
            if (tables.isEmpty()) {
                return;
            }
            try (Statement truncate = superuser.createStatement()) {
                truncate.execute("TRUNCATE " + String.join(", ", tables) + " CASCADE");
            }
        }
    }

    private static long count(Connection connection, String sql, String parameter) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(sql)) {
            query.setString(1, parameter);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }
}
