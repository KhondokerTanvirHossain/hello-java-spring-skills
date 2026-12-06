package com.elioo.audit.config;

import java.time.Clock;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.elioo.audit.adapter.in.messaging.RecordQuarantine;
import com.elioo.audit.console.ConsoleAuditor;
import com.elioo.audit.core.messaging.MessagingProperties;
import com.elioo.audit.core.messaging.Quarantine;
import com.elioo.audit.store.ActivityStore;
import com.elioo.audit.store.AuditEventStore;
import com.elioo.audit.store.QuarantineStore;

import tools.jackson.databind.json.JsonMapper;

/** The service's own properties, the quarantine the listeners' error handling uses, the audit trail's store and the console's auditor. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({AuditServiceProperties.class, MessagingProperties.class})
public class AuditConfig {

    @Bean
    public QuarantineStore quarantineStore(JdbcClient jdbcClient, JsonMapper jsonMapper, Clock clock) {
        return new QuarantineStore(jdbcClient, jsonMapper, clock);
    }

    @Bean
    public Quarantine quarantine(QuarantineStore quarantineStore) {
        return new RecordQuarantine(quarantineStore);
    }

    @Bean
    public AuditEventStore auditEventStore(JdbcClient jdbcClient, JsonMapper jsonMapper, Clock clock) {
        return new AuditEventStore(jdbcClient, jsonMapper, clock);
    }

    /** In every run mode: the run modes record their own work through it, with the console off. */
    @Bean
    public ConsoleAuditor consoleAuditor(AuditEventStore auditEventStore, JsonMapper jsonMapper, Clock clock,
            @Value("${management.opentelemetry.resource-attributes.service.version:unknown}") String serviceVersion) {
        return new ConsoleAuditor(auditEventStore, jsonMapper, clock, serviceVersion);
    }

    @Bean
    public ActivityStore activityStore(JdbcTemplate jdbcTemplate, Clock clock) {
        return new ActivityStore(jdbcTemplate, clock);
    }
}
