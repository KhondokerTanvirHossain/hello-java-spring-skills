package com.elioo.audit.tenant;

import java.time.Clock;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

import com.elioo.audit.adapter.in.messaging.TenantCommandListener;
import com.elioo.audit.console.ConsoleAuditor;
import com.elioo.audit.core.messaging.ResultSender;

import tools.jackson.databind.json.JsonMapper;

/** The registry's commands (T§5.7): the listener, the removal and the answers (the export is {@link TenantExportConfig}'s), only when {@code elioo.audit.tenancy.enabled}. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "elioo.audit.tenancy.enabled", havingValue = "true")
public class TenancyConfig {

    @Bean
    public TenantRemoval tenantRemoval(JdbcClient jdbcClient, PlatformTransactionManager transactionManager,
            ConsoleAuditor consoleAuditor) {
        return new TenantRemoval(jdbcClient, transactionManager, consoleAuditor);
    }

    @Bean
    public TenantCommandResults tenantCommandResults(ResultSender resultSender, JsonMapper jsonMapper,
            Clock clock) {
        return new TenantCommandResults(resultSender, jsonMapper, clock);
    }

    @Bean
    public TenantCommandListener tenantCommandListener(JsonMapper jsonMapper, TenantRemoval tenantRemoval,
            TenantExport tenantExport, TenantCommandResults tenantCommandResults) {
        return new TenantCommandListener(jsonMapper, tenantRemoval, tenantExport, tenantCommandResults);
    }
}
