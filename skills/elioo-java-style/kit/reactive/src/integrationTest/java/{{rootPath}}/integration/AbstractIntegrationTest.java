package {{root}}.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.List;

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
import org.testcontainers.postgresql.PostgreSQLContainer;

import {{root}}.integration.security.TestJwts;
import {{root}}.integration.security.TestPublicRoute;
import {{root}}.integration.security.TestSecurityConfig;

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
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureWebTestClient(timeout = "30000")
@ActiveProfiles({"test", "integration"})
@Import({TestSecurityConfig.class, TestPublicRoute.class})
@AutoConfigureTracing
@TestPropertySource(properties = {
    "management.tracing.export.otlp.enabled=false",
    "management.otlp.metrics.export.enabled=false"
})
public abstract class AbstractIntegrationTest {

    /** The service's schema; cleanup sweeps every base table in it. */
    protected static final String SCHEMA = "{{schema}}";

    // Singleton container: started once, shared by every subclass. Public: the migrate test makes its
    // own databases on it. A test may pause it to take the database away for a while, and unpauses it
    // in a finally block.
    public static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("{{schema}}_test")
            .withUsername("test")
            .withPassword("test");

    static {
        POSTGRES.start();
    }

    @Autowired
    protected WebTestClient webTestClient;

    @Autowired
    protected DatabaseClient databaseClient;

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
     * Empties every base table in the schema, read from information_schema, so a table added by
     * a later changeset is never missed (P7). The schema itself must exist: a misspelt SCHEMA
     * would otherwise sweep nothing and pass for the wrong reason. An existing schema with no
     * tables (a new project before its first slice) has nothing to clean.
     */
    @BeforeEach
    void cleanDatabase() {
        Long schemas = databaseClient.sql("SELECT count(*) AS n FROM information_schema.schemata WHERE schema_name = :schema")
                .bind("schema", SCHEMA)
                .map(row -> row.get("n", Long.class))
                .one().block();
        assertThat(schemas).as("schema " + SCHEMA + " exists").isEqualTo(1L);
        List<String> tables = databaseClient.sql("""
                SELECT table_name FROM information_schema.tables
                WHERE table_schema = :schema AND table_type = 'BASE TABLE'
                  AND table_name NOT LIKE 'databasechangelog%'
                """)
                .bind("schema", SCHEMA)
                .map(row -> row.get("table_name", String.class))
                .all().collectList().block();
        if (tables == null || tables.isEmpty()) {
            return;
        }
        databaseClient.sql("TRUNCATE " + String.join(", ",
                tables.stream().map(table -> SCHEMA + "." + table).toList()) + " CASCADE").then().block();
    }
}
