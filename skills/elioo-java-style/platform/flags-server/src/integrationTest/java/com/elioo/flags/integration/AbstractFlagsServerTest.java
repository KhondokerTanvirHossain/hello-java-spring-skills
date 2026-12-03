package com.elioo.flags.integration;

import java.sql.SQLException;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * Base for the server's integration tests (GUIDE §11): one Postgres container for the whole run, the
 * server on a random port, and the two database users of §5.6. Liquibase runs as the schema owner
 * ({@code flags_owner}, the container's own user); the server runs as the runtime user
 * ({@code flags_app}, created by {@code docker/init-db.sql}, as in compose).
 *
 * <p>Nothing is swept between tests: the runtime user may not delete an audit row, so a test removes
 * what it wrote through {@link #ownerJdbc()}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@ActiveProfiles({"test", "integration"})
public abstract class AbstractFlagsServerTest {

    /** A read token (40 characters), the first of the two the server accepts. */
    protected static final String READ_TOKEN = "read-token-aaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    /** The second read token (40 characters), as during a rotation. */
    protected static final String READ_TOKEN_2 = "read-token-bbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    /** The register token (40 characters). */
    protected static final String REGISTER_TOKEN = "register-token-ccccccccccccccccccccccccc";
    protected static final String ADMIN_USERNAME = "admin";
    protected static final String ADMIN_PASSWORD = "first-password-123";

    private static final String OWNER = "flags_owner";
    private static final String RUNTIME_USER = "flags_app";

    // Singleton container: started once, shared by every subclass.
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("flags")
            .withUsername(OWNER)
            .withPassword(OWNER)
            .withCopyFileToContainer(MountableFile.forHostPath("docker/init-db.sql"),
                    "/docker-entrypoint-initdb.d/init-db.sql");

    private static final JdbcClient OWNER_JDBC;

    static {
        POSTGRES.start();
        OWNER_JDBC = JdbcClient.create(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), OWNER, OWNER));
    }

    @LocalServerPort
    private int port;

    @Autowired
    protected RestTestClient restTestClient;

    @Autowired
    private JdbcClient jdbcClient;

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> RUNTIME_USER);
        registry.add("spring.datasource.password", () -> RUNTIME_USER);
        registry.add("spring.liquibase.user", () -> OWNER);
        registry.add("spring.liquibase.password", () -> OWNER);
        registry.add("spring.liquibase.parameters.runtimeUser", () -> RUNTIME_USER);
        // Each cached test context keeps its own pool: it opens only the connections it uses.
        registry.add("spring.datasource.hikari.minimum-idle", () -> "1");
        registry.add("management.tracing.export.enabled", () -> "false");
        registry.add("elioo.flags-server.read-tokens", () -> READ_TOKEN + "," + READ_TOKEN_2);
        registry.add("elioo.flags-server.register-tokens", () -> REGISTER_TOKEN);
        registry.add("elioo.flags-server.bootstrap-admin.username", () -> ADMIN_USERNAME);
        registry.add("elioo.flags-server.bootstrap-admin.password", () -> ADMIN_PASSWORD);
        // The suite carries spring-boot-starter-security-test (the kit's suite, copied), which puts
        // Spring Security on this classpath; until the server has its own chains its defaults stay off.
        registry.add("spring.autoconfigure.exclude", () -> String.join(",",
                "org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration",
                "org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration",
                "org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration",
                "org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration",
                "org.springframework.boot.security.autoconfigure.actuate.web.servlet.ManagementWebSecurityAutoConfiguration"));
    }

    /** The running server, as a browser or a service reaches it. */
    protected String baseUrl() {
        return "http://localhost:" + port;
    }

    /** The schema owner: for cleanup, and for reading rows the runtime user may not change. */
    protected static JdbcClient ownerJdbc() {
        return OWNER_JDBC;
    }

    /** The server's own JdbcClient, signed in as the runtime user. */
    protected JdbcClient appJdbc() {
        return jdbcClient;
    }

    /** The SQLState of the first {@link SQLException} in a failure's causes; null when there is none. */
    protected static String sqlState(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) {
                return sql.getSQLState();
            }
        }
        return null;
    }
}
