package com.elioo.tenants.database;

import java.util.LinkedHashMap;
import java.util.Map;

import javax.sql.DataSource;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.config.RegistryProperties.Database;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * The registry's way into each context database: one small Hikari pool per alias, signed in as that database's
 * {@code tenant_provisioner}. A pool opens its first connection when it is first used, so a database that is down
 * at start does not stop the registry; the provisioning that needs it fails, and is retried.
 *
 * <p>No wait without a bound (GUIDE §9 pool rule), as for the registry's own pool: the {@code database} and
 * {@code drop-database} steps run on the engine's one thread under its lock, so a context database that stopped
 * answering would otherwise hold every tenant's steps until the pod restarts. A 60 s socket timeout bounds each wait for
 * the server and TCP keepalive finds a dead peer; a 30 s {@code lock_timeout} makes the server itself give up a lock
 * wait (a {@code DROP SCHEMA} behind a service's open transaction) before the socket timeout leaves the statement
 * running there. The step then fails, and a retry runs it again: every statement is safe to run twice.
 */
public class ContextDatabases implements AutoCloseable {

    private static final int MAX_POOL_SIZE = 2;
    private static final long CONNECTION_TIMEOUT_MS = 3000;
    /** Seconds each wait for the server may take (pgjdbc's {@code socketTimeout}). */
    static final String SOCKET_TIMEOUT_SECONDS = "60";
    /** The session's server settings: a lock wait ends at 30 s, before the socket timeout. */
    static final String SESSION_OPTIONS = "-c lock_timeout=30s";

    private final Map<String, HikariDataSource> pools = new LinkedHashMap<>();

    public ContextDatabases(RegistryProperties settings) {
        settings.databases().forEach((alias, database) -> pools.put(alias, pool(alias, database)));
    }

    private static HikariDataSource pool(String alias, Database database) {
        return new HikariDataSource(config(alias, database));
    }

    /** The pool's settings for one alias. */
    static HikariConfig config(String alias, Database database) {
        HikariConfig config = new HikariConfig();
        config.setPoolName("context-" + alias);
        config.setJdbcUrl(database.url());
        config.setUsername(database.username());
        config.setPassword(database.password());
        config.setMaximumPoolSize(MAX_POOL_SIZE);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(CONNECTION_TIMEOUT_MS);
        config.setInitializationFailTimeout(-1);
        config.addDataSourceProperty("socketTimeout", SOCKET_TIMEOUT_SECONDS);
        config.addDataSourceProperty("tcpKeepAlive", "true");
        config.addDataSourceProperty("options", SESSION_OPTIONS);
        return config;
    }

    /**
     * The pool of a database alias.
     *
     * @throws IllegalStateException the alias is not configured
     */
    public DataSource of(String alias) {
        DataSource pool = pools.get(alias);
        if (pool == null) {
            throw new IllegalStateException("No context database is configured under the alias '" + alias + "'");
        }
        return pool;
    }

    /** Closes every pool. */
    @Override
    public void close() {
        pools.values().forEach(HikariDataSource::close);
    }
}
