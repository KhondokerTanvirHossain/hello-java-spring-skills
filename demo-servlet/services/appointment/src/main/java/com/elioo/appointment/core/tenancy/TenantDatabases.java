package com.elioo.appointment.core.tenancy;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import javax.sql.DataSource;

import org.springframework.jdbc.datasource.SimpleDriverDataSource;

import com.elioo.appointment.core.config.DatabaseAliases;
import com.zaxxer.hikari.HikariDataSource;

/**
 * The pools of the service's databases, one per alias, each named {@code elioo-db-<alias>} (P51, P36). It owns them and
 * closes them with the application. Kit jobs that work on the platform tables with no tenant (the outbox relay, the
 * idempotency purge) run once per alias with {@link #callOn}; the base kit's code reaches it as {@link DatabaseAliases}.
 * The relay's lock takes its session from {@link #unpooled}, on the alias's own JDBC URL and login.
 */
public final class TenantDatabases implements DatabaseAliases, AutoCloseable {

    private static final ThreadLocal<String> NAMED = new ThreadLocal<>();

    private final Map<String, HikariDataSource> pools;

    TenantDatabases(Map<String, HikariDataSource> pools) {
        this.pools = new LinkedHashMap<>(pools);
    }

    /** The aliases of the databases the service connects to. */
    @Override
    public List<String> aliases() {
        return List.copyOf(pools.keySet());
    }

    /** {@link #callOn}, for the base kit's code. */
    @Override
    public <T> T runOn(String alias, Supplier<T> work) {
        return callOn(alias, work);
    }

    /** Runs {@code work} so that every connection it takes comes from {@code alias}'s pool, whatever tenant is bound. */
    public static <T> T callOn(String alias, Supplier<T> work) {
        String outer = NAMED.get();
        NAMED.set(alias);
        try {
            return work.get();
        } finally {
            if (outer == null) {
                NAMED.remove();
            } else {
                NAMED.set(outer);
            }
        }
    }

    /**
     * A driver {@code DataSource} on the alias's JDBC URL and login, outside its pool.
     *
     * @throws IllegalArgumentException the alias names no database of the service
     * @throws IllegalStateException     no JDBC driver takes the alias's URL
     */
    @Override
    public DataSource unpooled(String alias) {
        HikariDataSource pool = pools.get(alias);
        if (pool == null) {
            throw new IllegalArgumentException("No database alias " + alias);
        }
        try {
            return new SimpleDriverDataSource(DriverManager.getDriver(pool.getJdbcUrl()), pool.getJdbcUrl(),
                    pool.getUsername(), pool.getPassword());
        } catch (SQLException e) {
            throw new IllegalStateException("No JDBC driver for database alias " + alias, e);
        }
    }

    /** The alias {@link #callOn} named on this thread, or null. */
    static String named() {
        return NAMED.get();
    }

    Map<String, DataSource> dataSources() {
        return Map.copyOf(pools);
    }

    @Override
    public void close() {
        pools.values().forEach(HikariDataSource::close);
    }
}
