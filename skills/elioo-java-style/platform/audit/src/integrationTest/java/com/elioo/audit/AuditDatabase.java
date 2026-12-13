package com.elioo.audit;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

import org.springframework.boot.SpringApplication;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * One Postgres for the whole integration run, set up as the service's database is: the two users of
 * {@code compose/init-users.sql} (the image runs it on first start), then the migrate run mode run
 * as the owner, through the real entry point. The passwords are the ones in that file. The migrate runs with
 * {@code AUDIT_TENANCY_ENABLED=true}, as a multi-tenant system's Job does, so the runtime user may call the tenant
 * removal: the tenancy tests share this database. A test that migrates it again passes the same value.
 */
public final class AuditDatabase {

    public static final String OWNER = "audit_owner";
    public static final String OWNER_PASSWORD = "audit_owner_local";
    public static final String RUNTIME = "audit_app";
    public static final String RUNTIME_PASSWORD = "audit_app_local";
    /** A digest key for tests only: 32 bytes or more, as the service requires. */
    public static final String DIGEST_KEY = "local-only-digest-key-0123456789abcdef";
    /** Where the runs of one test JVM write digests: a {@code file:} destination, as a local run's. */
    public static final Path DIGESTS = digestDirectory();
    /** What the migrate runs with: the runtime user may call {@code audit.remove_tenant_streams}. */
    public static final String TENANCY_ON = "--AUDIT_TENANCY_ENABLED=true";

    public static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("audit")
            .withUsername("postgres")
            .withPassword("postgres")
            .withCopyFileToContainer(MountableFile.forHostPath("compose/init-users.sql"),
                    "/docker-entrypoint-initdb.d/init-users.sql");

    static {
        POSTGRES.start();
        int code = SpringApplication.exit(AuditApplication.start(runArgs("--elioo.audit.migrate", TENANCY_ON)));
        if (code != 0) {
            throw new IllegalStateException("the migrate run mode exited with " + code);
        }
    }

    private AuditDatabase() {
    }

    /** The environment variables a run needs, as the command line carries them. */
    public static String[] runArgs(String... extra) {
        String[] fixed = {
            "--AUDIT_DB_URL=" + POSTGRES.getJdbcUrl(),
            "--AUDIT_DB_USER=" + RUNTIME,
            "--AUDIT_DB_PASSWORD=" + RUNTIME_PASSWORD,
            "--AUDIT_DB_MIGRATION_USER=" + OWNER,
            "--AUDIT_DB_MIGRATION_PASSWORD=" + OWNER_PASSWORD,
            digestArgs()[0],
            digestArgs()[1],
        };
        String[] all = new String[fixed.length + extra.length];
        System.arraycopy(extra, 0, all, 0, extra.length);
        System.arraycopy(fixed, 0, all, extra.length, fixed.length);
        return all;
    }

    /**
     * The digest destination and key a service run needs (GUIDE §17: a service run without them refuses to
     * start), as the command line carries them.
     */
    public static String[] digestArgs() {
        return new String[] {"--AUDIT_DIGEST_DESTINATION=" + DIGESTS.toUri(), "--AUDIT_DIGEST_KEY=" + DIGEST_KEY};
    }

    private static Path digestDirectory() {
        try {
            return Files.createTempDirectory("audit-digests");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static Connection asOwner() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), OWNER, OWNER_PASSWORD);
    }

    public static Connection asRuntime() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), RUNTIME, RUNTIME_PASSWORD);
    }

    public static Connection asSuperuser() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
