package com.elioo.flags.integration;

import java.sql.SQLException;

import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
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
 * what it wrote through {@link #ownerJdbc()}. The one exception is the bootstrap admin, which every
 * test shares: after each test its row is put back as the bootstrap left it (its first password,
 * still temporary, enabled, unlocked), so {@link #signInAsAdmin()} always meets the forced change.
 */
// The tests reach the server over plain HTTP: a Secure session cookie would never come back, so they
// set the environment name application.properties reads (FLAGS_COOKIE_SECURE), as a local run does. A
// subclass that wants the production default declares its own @SpringBootTest without it.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"FLAGS_COOKIE_SECURE=false", "server.address=127.0.0.1"})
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
    /** What {@link #signInAsAdmin()} changes the admin's temporary password to. */
    protected static final String ADMIN_NEW_PASSWORD = "second-password-456";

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
    /** The bootstrap password's hash, made once: bcrypt at cost 12 takes a quarter of a second. */
    private static String adminFirstHash;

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
    }

    /** Puts the bootstrap admin back as the bootstrap left it, whatever the test did to it. */
    @AfterEach
    void restoreBootstrapAdmin() {
        if (adminFirstHash == null) {
            adminFirstHash = new BCryptPasswordEncoder(12).encode(ADMIN_PASSWORD);
        }
        OWNER_JDBC.sql("""
                UPDATE flags.console_user SET password_hash = :hash, must_change_password = true, enabled = true,
                    failed_attempts = 0, locked_until = NULL
                WHERE username = :name""")
                .param("hash", adminFirstHash)
                .param("name", ADMIN_USERNAME)
                .update();
    }

    /** Signs in as the bootstrap admin, completing its forced password change. */
    protected ConsoleSession signInAsAdmin() {
        return ConsoleSession.signIn(baseUrl(), ADMIN_USERNAME, ADMIN_PASSWORD, ADMIN_NEW_PASSWORD);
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
