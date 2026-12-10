package com.elioo.appointment.core.tenancy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.elioo.appointment.core.config.DatabaseAliases;

import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.pool.PoolMetrics;
import io.r2dbc.spi.ConnectionFactory;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;
import reactor.util.context.ContextView;

/**
 * The pools of the service's databases, one per alias, each named {@code elioo-db-<alias>} (P51, P36). It owns them and
 * closes them with the application. Kit jobs that work on the platform tables with no tenant (the outbox relay, the
 * idempotency purge) run once per alias, with {@link #on} in their Reactor context; the base kit's code reaches it as
 * {@link DatabaseAliases}. The relay's lock takes its session from {@link #unpooled}: the alias's pool's own factory.
 */
public final class TenantDatabases implements DatabaseAliases, AutoCloseable {

    /** The Reactor context key of the alias {@link #on} names. */
    static final String KEY = "elioo.tenancy.database";

    private final Map<String, ConnectionPool> pools;

    TenantDatabases(Map<String, ConnectionPool> pools) {
        this.pools = new LinkedHashMap<>(pools);
    }

    /** The aliases of the databases the service connects to. */
    @Override
    public List<String> aliases() {
        return List.copyOf(pools.keySet());
    }

    /** {@code work} with {@link #on} in its context, for the base kit's code. */
    @Override
    public <T> Mono<T> runOn(String alias, Mono<T> work) {
        return work.contextWrite(on(alias));
    }

    /**
     * The alias's pool's own factory ({@code ConnectionPool#unwrap()}): connections to its database outside the pool.
     *
     * @throws IllegalArgumentException the alias names no database of the service
     */
    @Override
    public ConnectionFactory unpooled(String alias) {
        ConnectionPool pool = pools.get(alias);
        if (pool == null) {
            throw new IllegalArgumentException("No database alias " + alias);
        }
        return pool.unwrap();
    }

    /**
     * For {@code contextWrite}: every connection the chain upstream of it takes comes from {@code alias}'s pool, whatever
     * tenant is bound.
     */
    public static Context on(String alias) {
        return Context.of(KEY, alias);
    }

    /** The alias {@link #on} named in the context, if any. */
    static Optional<String> named(ContextView context) {
        return context.getOrEmpty(KEY);
    }

    /** The live numbers of the alias's pool: its size, the connections it holds and lends. */
    public Optional<PoolMetrics> metrics(String alias) {
        return Optional.ofNullable(pools.get(alias)).flatMap(ConnectionPool::getMetrics);
    }

    Map<String, ConnectionFactory> connectionFactories() {
        return Map.copyOf(pools);
    }

    @Override
    public void close() {
        pools.values().forEach(ConnectionPool::dispose);
    }
}
