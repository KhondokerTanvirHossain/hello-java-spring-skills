package com.elioo.tenants.config;

import java.time.Clock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.tenants.core.messaging.OutboxWriter;
import com.elioo.tenants.core.messaging.TraceContextCodec;
import com.elioo.tenants.lifecycle.StepStore;
import com.elioo.tenants.messaging.TenantCommands;
import com.elioo.tenants.tenant.CommandResultStore;
import com.elioo.tenants.tenant.HostsChanged;
import com.elioo.tenants.tenant.TenantChange;
import com.elioo.tenants.tenant.TenantEvents;
import com.elioo.tenants.tenant.TenantHistory;
import com.elioo.tenants.tenant.TenantStore;

import tools.jackson.databind.json.JsonMapper;

/**
 * The tenant record's beans, in the service run only: the migrate run mode touches no tenant. The outbox writer and
 * the relay come from the kit's {@code MessagingConfig}; the relay runs only with {@code elioo.messaging.enabled}.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "elioo.tenant-registry.run-mode", havingValue = "SERVICE", matchIfMissing = true)
class TenantConfig {

    @Bean
    TenantStore tenantStore(JdbcClient jdbcClient, TransactionTemplate transactionTemplate, JsonMapper jsonMapper, Clock clock) {
        return new TenantStore(jdbcClient, transactionTemplate, jsonMapper, clock);
    }

    @Bean
    TenantHistory tenantHistory(JdbcClient jdbcClient, JsonMapper jsonMapper, Clock clock) {
        return new TenantHistory(jdbcClient, jsonMapper, clock);
    }

    @Bean
    CommandResultStore commandResultStore(JdbcClient jdbcClient) {
        return new CommandResultStore(jdbcClient);
    }

    @Bean
    TenantChange tenantChange(TenantStore tenantStore, TenantHistory tenantHistory, TenantEvents tenantEvents, StepStore stepStore,
            RegistryProperties settings, TransactionTemplate transactionTemplate, Clock clock,
            ObjectProvider<HostsChanged> hostsChanged) {
        return new TenantChange(tenantStore, tenantHistory, tenantEvents, stepStore, settings, transactionTemplate, clock,
                hostsChanged.getIfAvailable(() -> tenant -> null));
    }

    @Bean
    TenantCommands tenantCommands(OutboxWriter outboxWriter, CommandResultStore commandResultStore, JsonMapper jsonMapper,
            Clock clock, TraceContextCodec traceContextCodec, @Value("${spring.application.name}") String serviceName) {
        return new TenantCommands(outboxWriter, commandResultStore, jsonMapper, clock, traceContextCodec, serviceName);
    }

    @Bean
    TenantEvents tenantEvents(OutboxWriter outboxWriter, JsonMapper jsonMapper, Clock clock,
            TraceContextCodec traceContextCodec, @Value("${spring.application.name}") String serviceName) {
        return new TenantEvents(outboxWriter, jsonMapper, clock, traceContextCodec, serviceName);
    }
}
