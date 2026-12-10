package com.elioo.tenants.support;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

import org.springframework.boot.SpringApplication;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

import com.elioo.tenants.TenantRegistryApplication;

/**
 * One Postgres for the whole integration run, set up as the registry's database is: the two users of
 * {@code compose/init-users.sql} (the image runs it on first start), then the migrate run mode run
 * as the owner, through the real entry point. The passwords are the ones in that file.
 */
public final class RegistryDatabase {

    public static final String OWNER = "registry_owner";
    public static final String OWNER_PASSWORD = "registry_owner_local";
    public static final String RUNTIME = "registry_app";
    public static final String RUNTIME_PASSWORD = "registry_app_local";

    public static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine")
            .withDatabaseName("registry")
            .withUsername("postgres")
            .withPassword("postgres")
            .withCopyFileToContainer(MountableFile.forHostPath("compose/init-users.sql"),
                    "/docker-entrypoint-initdb.d/init-users.sql");

    static {
        POSTGRES.start();
        int code = SpringApplication.exit(TenantRegistryApplication.start(runArgs("--elioo.tenant-registry.migrate")));
        if (code != 0) {
            throw new IllegalStateException("the migrate run mode exited with " + code);
        }
    }

    private RegistryDatabase() {
    }

    /** The environment variables a run needs, as the command line carries them. */
    public static String[] runArgs(String... extra) {
        String[] fixed = {
            "--REGISTRY_DB_URL=" + POSTGRES.getJdbcUrl(),
            "--REGISTRY_DB_USER=" + RUNTIME,
            "--REGISTRY_DB_PASSWORD=" + RUNTIME_PASSWORD,
            "--REGISTRY_DB_MIGRATION_USER=" + OWNER,
            "--REGISTRY_DB_MIGRATION_PASSWORD=" + OWNER_PASSWORD,
        };
        String[] all = new String[fixed.length + extra.length];
        System.arraycopy(extra, 0, all, 0, extra.length);
        System.arraycopy(fixed, 0, all, extra.length, fixed.length);
        return all;
    }

    public static Connection asOwner() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), OWNER, OWNER_PASSWORD);
    }

    public static Connection asRuntime() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), RUNTIME, RUNTIME_PASSWORD);
    }
}
