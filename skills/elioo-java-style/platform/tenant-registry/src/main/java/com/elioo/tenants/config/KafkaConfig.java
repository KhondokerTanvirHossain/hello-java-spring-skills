package com.elioo.tenants.config;

import java.time.Clock;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.kafka.autoconfigure.ConcurrentKafkaListenerContainerFactoryConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.listener.ContainerProperties.AckMode;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.tenants.messaging.CommandResultListener;
import com.elioo.tenants.messaging.MigrationReportListener;
import com.elioo.tenants.messaging.MigrationReports;
import com.elioo.tenants.tenant.CommandResultStore;
import com.elioo.tenants.tenant.TenantChange;
import com.elioo.tenants.tenant.TenantStore;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * What the registry reads from Kafka (the migrators' reports and the services' command results), in the service run only and only with {@code elioo.messaging.enabled}: with the
 * switch off no listener exists, so a local run needs no broker, and the migrate run mode never touches Kafka. The consumer
 * reads strings (the migrators' JSON) in the group {@code tenant-registry}, and commits each record once the listener
 * has returned ({@code RECORD}); {@code application.properties} carries the rest (GUIDE §16).
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "elioo.tenant-registry.run-mode", havingValue = "SERVICE", matchIfMissing = true)
class KafkaConfig {

    /** The listeners and their container factory: only with {@code elioo.messaging.enabled}. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "elioo.messaging.enabled", havingValue = "true")
    static class Listeners {

        /** The bean name a {@code @KafkaListener(containerFactory = …)} gives. */
        static final String CONTAINER_FACTORY = "registryListenerContainerFactory";

        @Bean(CONTAINER_FACTORY)
        ConcurrentKafkaListenerContainerFactory<Object, Object> registryListenerContainerFactory(
                ConcurrentKafkaListenerContainerFactoryConfigurer configurer, ConsumerFactory<Object, Object> consumers) {
            ConcurrentKafkaListenerContainerFactory<Object, Object> factory = new ConcurrentKafkaListenerContainerFactory<>();
            configurer.configure(factory, consumers);
            factory.getContainerProperties().setAckMode(AckMode.RECORD);
            return factory;
        }

        @Bean
        MigrationReportListener migrationReportListener(MigrationReports migrationReports, TenantStore tenantStore,
                TenantChange tenantChange, TransactionTemplate transactionTemplate, MeterRegistry meterRegistry, Clock clock) {
            return new MigrationReportListener(migrationReports, tenantStore, tenantChange, transactionTemplate, meterRegistry, clock);
        }

        @Bean
        CommandResultListener commandResultListener(CommandResultStore commandResultStore, TenantStore tenantStore,
                TransactionTemplate transactionTemplate, MeterRegistry meterRegistry) {
            return new CommandResultListener(commandResultStore, tenantStore, transactionTemplate, meterRegistry);
        }
    }
}
