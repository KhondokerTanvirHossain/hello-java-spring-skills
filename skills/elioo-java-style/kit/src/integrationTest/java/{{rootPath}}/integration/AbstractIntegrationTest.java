package {{root}}.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.context.annotation.Import;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

import {{root}}.integration.security.TestJwts;
import {{root}}.integration.security.TestSecurityConfig;

/**
 * Base for integration tests (GUIDE §11): one Postgres container for the whole run, WebTestClient
 * on a random port, outside services replaced by test configs.
 *
 * <p>Tokens are real and signed ({@code TestJwts}); {@link TestSecurityConfig} verifies them with
 * the test key. Add {@code @Import} of the test configurations that replace other outside
 * services (notification sender) on this class.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureWebTestClient(timeout = "30000")
@ActiveProfiles({"test", "integration"})
@Import(TestSecurityConfig.class)
public abstract class AbstractIntegrationTest {

    /** The service's schema; cleanup sweeps every base table in it. */
    protected static final String SCHEMA = "{{schema}}";

    // Singleton container: started once, shared by every subclass.
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine")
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

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.r2dbc.url", () -> String.format("r2dbc:postgresql://%s:%d/%s",
                POSTGRES.getHost(), POSTGRES.getMappedPort(5432), POSTGRES.getDatabaseName()));
        registry.add("spring.r2dbc.username", POSTGRES::getUsername);
        registry.add("spring.r2dbc.password", POSTGRES::getPassword);
        registry.add("spring.liquibase.url", POSTGRES::getJdbcUrl);
        registry.add("spring.liquibase.user", POSTGRES::getUsername);
        registry.add("spring.liquibase.password", POSTGRES::getPassword);
        registry.add("management.tracing.enabled", () -> "false");
        registry.add("spring.security.oauth2.resourceserver.jwt.audiences", () -> TestJwts.AUDIENCE);
        // The kit's own tests use the patient and doctor roles; the service's own role stays configured.
        registry.add("elioo.security.roles", () -> "{{role}},patient,doctor");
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
