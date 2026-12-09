package {{root}}.core.tenancy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import javax.sql.DataSource;

import {{root}}.core.config.DatabaseAliases;
import com.zaxxer.hikari.HikariDataSource;

/**
 * The pools of the service's databases, one per alias, each named {@code elioo-db-<alias>} (P51, P36). It owns them and
 * closes them with the application. Kit jobs that work on the platform tables with no tenant (the outbox relay, the
 * idempotency purge) run once per alias with {@link #callOn}; the base kit's code reaches it as {@link DatabaseAliases}.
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
