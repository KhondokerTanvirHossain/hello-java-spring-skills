package com.elioo.appointment.core.config;

import java.util.List;

import io.r2dbc.spi.ConnectionFactory;
import reactor.core.publisher.Mono;

/**
 * The service's databases, for the kit's jobs on its own tables that run with no tenant (P51, R9): the idempotency
 * purge runs once on each, and the outbox relay runs once per database. The base kit declares it and the tenancy layer's
 * {@code TenantDatabases} implements it when tenants are placed in schemas of their own, with one pool per database
 * ({@link DatabaseAliasesCondition.Present}); a service without that bean has one database and each job runs once, as
 * before.
 */
public interface DatabaseAliases {

    /** The aliases of the databases the service connects to, in a fixed order. */
    List<String> aliases();

    /** {@code work}, with every connection it takes from {@code alias}'s pool. Nothing happens until subscribed. */
    <T> Mono<T> runOn(String alias, Mono<T> work);

    /**
     * The factory under {@code alias}'s pool: connections to its database outside the pool, for a session the caller
     * keeps, as the outbox relay's lock does.
     */
    ConnectionFactory unpooled(String alias);
}
