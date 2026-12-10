package com.elioo.appointment.core.tenancy;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.util.Assert;

import com.elioo.appointment.core.config.DatabaseAliasesCondition;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.micrometer.MicrometerMetricsTrackerFactory;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * The tenant data path (P51): a pool per database, one routing {@code DataSource} the code sees, and the transaction
 * manager that opens a tenant transaction. Present only with tenancy on, {@code elioo.tenancy.platform-database} set and
 * {@code elioo.tenancy.isolation=schema} (R20, {@link DatabaseAliasesCondition}); without them the service keeps its
 * one {@code spring.datasource} pool and Boot's own. With these beans Boot's pool backs off.
 */
@Configuration
@Conditional(DatabaseAliasesCondition.Present.class)
public class TenancyDataConfig {

    /**
     * Every pool is a {@code HikariDataSource} named {@code elioo-db-<alias>}. The size is the alias's own (P36); the rest
     * of Hikari's settings ({@code connection-timeout}, {@code minimum-idle}) are the service's
     * {@code spring.datasource.hikari.*}, the same for every pool. Only the platform database must be reachable at
     * start: another database being down must not keep the service from serving the tenants on the rest (P38). Each pool
     * has Hikari's {@code hikaricp.*} meters, tagged {@code pool=elioo-db-<alias>}: Boot instruments only the pool it can
     * see, the platform database's behind the routing {@code DataSource}.
     */
    @Bean(destroyMethod = "close")
    TenantDatabases tenantDatabases(TenancyProperties properties, Environment environment,
            ObjectProvider<MeterRegistry> meters) {
        Assert.state(properties.databases().containsKey(properties.platformDatabase()),
                "elioo.tenancy.platform-database names no alias of elioo.tenancy.databases");
        Map<String, HikariDataSource> pools = new LinkedHashMap<>();
        try {
            properties.databases().forEach((alias, database) -> {
                HikariConfig config = new HikariConfig();
                Binder.get(environment).bind("spring.datasource.hikari", Bindable.ofInstance(config));
                config.setPoolName("elioo-db-" + alias);
                config.setJdbcUrl(database.jdbcUrl());
                config.setUsername(database.username());
                config.setPassword(database.password());
                config.setMaximumPoolSize(database.maxPoolSize());
                meters.ifAvailable(registry -> config.setMetricsTrackerFactory(new MicrometerMetricsTrackerFactory(registry)));
                if (!alias.equals(properties.platformDatabase())) {
                    config.setInitializationFailTimeout(-1);
                }
                pools.put(alias, new HikariDataSource(config));
            });
        } catch (RuntimeException e) {
            pools.values().forEach(HikariDataSource::close);
            throw e;
        }
        return new TenantDatabases(pools);
    }

    @Bean
    @Primary
    TenantRoutingDataSource dataSource(TenantDatabases databases, TenantDirectory directory, TenancyProperties properties) {
        return new TenantRoutingDataSource(databases.dataSources(), directory, properties);
    }

    @Bean
    PlatformTransactionManager transactionManager(TenantRoutingDataSource dataSource, TenancyProperties properties) {
        return new TenantJdbcTransactionManager(dataSource, properties);
    }
}
