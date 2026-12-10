package com.elioo.appointment.core.tenancy;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.r2dbc.autoconfigure.R2dbcProperties;
import org.springframework.boot.r2dbc.metrics.ConnectionPoolMetrics;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

import com.elioo.appointment.core.config.DatabaseAliasesCondition;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.pool.ConnectionPoolConfiguration;
import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactoryOptions;

/**
 * The tenant data path (P51): a pool per database, one routing {@code ConnectionFactory} the code sees, and the
 * transaction manager that opens a tenant transaction. Present only with tenancy on,
 * {@code elioo.tenancy.platform-database} set and {@code elioo.tenancy.isolation=schema} (R20,
 * {@link DatabaseAliasesCondition}); without them the service keeps its one {@code spring.r2dbc} pool and Boot's own.
 * With these beans Boot's pool and transaction manager back off.
 */
@Configuration
@Conditional(DatabaseAliasesCondition.Present.class)
public class TenancyDataConfig {

    /**
     * Every pool is an r2dbc-pool {@code ConnectionPool} named {@code elioo-db-<alias>}, on the alias's R2DBC URL and
     * login. The size is the alias's own (P36); the rest of the pool's settings ({@code max-acquire-time},
     * {@code validation-depth}: {@code remote} in the kit, P50) are the service's {@code spring.r2dbc.pool.*}, the same
     * for every pool. A pool opens its connections when first asked, as the service's one pool does without tenancy: a
     * database being down keeps no other tenant from being served (P38). Each pool has Boot's {@code r2dbc.pool.*} meters,
     * tagged {@code name=elioo-db-<alias>}: Boot instruments only pool beans, and these are not.
     */
    @Bean(destroyMethod = "close")
    TenantDatabases tenantDatabases(TenancyProperties properties, Environment environment,
            ObjectProvider<MeterRegistry> meters) {
        Assert.state(properties.databases().containsKey(properties.platformDatabase()),
                "elioo.tenancy.platform-database names no alias of elioo.tenancy.databases");
        R2dbcProperties.Pool settings = new R2dbcProperties.Pool();
        Binder.get(environment).bind("spring.r2dbc.pool", Bindable.ofInstance(settings));
        Map<String, ConnectionPool> pools = new LinkedHashMap<>();
        try {
            properties.databases().forEach((alias, database) -> {
                Assert.state(StringUtils.hasText(database.r2dbcUrl()),
                        "elioo.tenancy.databases." + alias + ".r2dbc-url is not set");
                pools.put(alias, new ConnectionPool(pool(alias, database, settings)));
            });
        } catch (RuntimeException e) {
            pools.values().forEach(ConnectionPool::dispose);
            throw e;
        }
        meters.ifAvailable(registry -> pools.forEach((alias, pool) ->
                new ConnectionPoolMetrics(pool, "elioo-db-" + alias, Tags.empty()).bindTo(registry)));
        return new TenantDatabases(pools);
    }

    private static ConnectionPoolConfiguration pool(String alias, TenantDatabase database, R2dbcProperties.Pool settings) {
        ConnectionFactoryOptions.Builder options = ConnectionFactoryOptions.parse(database.r2dbcUrl()).mutate()
                .option(ConnectionFactoryOptions.USER, database.username());
        if (database.password() != null) {
            options.option(ConnectionFactoryOptions.PASSWORD, database.password());
        }
        int size = database.maxPoolSize();
        ConnectionPoolConfiguration.Builder pool = ConnectionPoolConfiguration.builder(ConnectionFactories.get(options.build()))
                .name("elioo-db-" + alias)
                .maxSize(size)
                .initialSize(Math.min(settings.getInitialSize(), size))
                .minIdle(Math.min(settings.getMinIdle(), size))
                .maxIdleTime(settings.getMaxIdleTime())
                .acquireRetry(settings.getAcquireRetry())
                .validationDepth(settings.getValidationDepth());
        if (settings.getMaxAcquireTime() != null) {
            pool.maxAcquireTime(settings.getMaxAcquireTime());
        }
        if (settings.getMaxLifeTime() != null) {
            pool.maxLifeTime(settings.getMaxLifeTime());
        }
        if (settings.getMaxCreateConnectionTime() != null) {
            pool.maxCreateConnectionTime(settings.getMaxCreateConnectionTime());
        }
        if (settings.getMaxValidationTime() != null) {
            pool.maxValidationTime(settings.getMaxValidationTime());
        }
        if (StringUtils.hasText(settings.getValidationQuery())) {
            pool.validationQuery(settings.getValidationQuery());
        }
        return pool.build();
    }

    @Bean
    @Primary
    TenantRoutingConnectionFactory connectionFactory(TenantDatabases databases, TenantDirectory directory,
            TenancyProperties properties) {
        return new TenantRoutingConnectionFactory(databases.connectionFactories(), directory, properties);
    }

    /** The tenant transaction manager behind its tenant-change check (see {@link TenantR2dbcTransactionManager#guarded()}). */
    @Bean
    ReactiveTransactionManager transactionManager(TenantRoutingConnectionFactory connectionFactory,
            TenancyProperties properties) {
        return new TenantR2dbcTransactionManager(connectionFactory, properties).guarded();
    }
}
