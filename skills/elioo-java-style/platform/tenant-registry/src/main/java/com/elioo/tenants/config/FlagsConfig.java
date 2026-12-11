package com.elioo.tenants.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.elioo.tenants.flags.DeleteFlagsStep;
import com.elioo.tenants.flags.FlagsClient;
import com.elioo.tenants.flags.SeedFlagsStep;

/** The flags steps, in the service run only: the migrate run mode talks to no flags server. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "elioo.tenant-registry.run-mode", havingValue = "SERVICE", matchIfMissing = true)
class FlagsConfig {

    @Bean
    FlagsClient flagsClient(RegistryProperties settings) {
        return new FlagsClient(settings.flags());
    }

    @Bean
    SeedFlagsStep seedFlagsStep(FlagsClient flagsClient, RegistryProperties settings) {
        return new SeedFlagsStep(flagsClient, settings);
    }

    @Bean
    DeleteFlagsStep deleteFlagsStep(FlagsClient flagsClient) {
        return new DeleteFlagsStep(flagsClient);
    }
}
