package com.elioo.tenants.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.elioo.tenants.database.ContextDatabases;
import com.elioo.tenants.database.DatabaseProvisioner;
import com.elioo.tenants.database.DatabaseStep;
import com.elioo.tenants.database.DropDatabaseStep;

/** The database steps, in the service run only: the migrate run mode touches no context database. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "elioo.tenant-registry.run-mode", havingValue = "SERVICE", matchIfMissing = true)
class DatabaseConfig {

    @Bean(destroyMethod = "close")
    ContextDatabases contextDatabases(RegistryProperties settings) {
        return new ContextDatabases(settings);
    }

    @Bean
    DatabaseProvisioner databaseProvisioner(ContextDatabases contextDatabases) {
        return new DatabaseProvisioner(contextDatabases);
    }

    @Bean
    DatabaseStep databaseStep(DatabaseProvisioner databaseProvisioner, RegistryProperties settings) {
        return new DatabaseStep(databaseProvisioner, settings);
    }

    @Bean
    DropDatabaseStep dropDatabaseStep(DatabaseProvisioner databaseProvisioner) {
        return new DropDatabaseStep(databaseProvisioner);
    }
}
