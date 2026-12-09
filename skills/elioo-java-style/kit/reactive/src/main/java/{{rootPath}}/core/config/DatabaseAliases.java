package {{root}}.core.config;

import java.util.List;

import reactor.core.publisher.Mono;

/**
 * The service's databases, for the kit's jobs on its own tables that run with no tenant (P51, R9): the idempotency
 * purge runs once on each. The base kit declares it and the tenancy layer's {@code TenantDatabases} implements it when
 * tenants are placed in schemas of their own, with one pool per database; a service without that bean has one database
 * and each job runs once, as before.
 */
public interface DatabaseAliases {

    /** The aliases of the databases the service connects to, in a fixed order. */
    List<String> aliases();

    /** {@code work}, with every connection it takes from {@code alias}'s pool. Nothing happens until subscribed. */
    <T> Mono<T> runOn(String alias, Mono<T> work);
}
