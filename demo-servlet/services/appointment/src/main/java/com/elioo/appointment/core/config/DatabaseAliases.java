package com.elioo.appointment.core.config;

import java.util.List;
import java.util.function.Supplier;

import javax.sql.DataSource;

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

    /** Runs {@code work} so that every connection it takes comes from {@code alias}'s pool. */
    <T> T runOn(String alias, Supplier<T> work);

    /**
     * Single connections to {@code alias}'s database on its own settings (its JDBC URL and login), outside its pool: for
     * a session the caller keeps, as the outbox relay's lock does.
     */
    DataSource unpooled(String alias);
}
