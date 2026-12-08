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
 */
public class ContextDatabases implements AutoCloseable {

    private static final int MAX_POOL_SIZE = 2;
    private static final long CONNECTION_TIMEOUT_MS = 3000;

    private final Map<String, HikariDataSource> pools = new LinkedHashMap<>();

    public ContextDatabases(RegistryProperties settings) {
        settings.databases().forEach((alias, database) -> pools.put(alias, pool(alias, database)));
    }

    private static HikariDataSource pool(String alias, Database database) {
        HikariConfig config = new HikariConfig();
        config.setPoolName("context-" + alias);
        config.setJdbcUrl(database.url());
        config.setUsername(database.username());
        config.setPassword(database.password());
        config.setMaximumPoolSize(MAX_POOL_SIZE);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(CONNECTION_TIMEOUT_MS);
        config.setInitializationFailTimeout(-1);
        return new HikariDataSource(config);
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
