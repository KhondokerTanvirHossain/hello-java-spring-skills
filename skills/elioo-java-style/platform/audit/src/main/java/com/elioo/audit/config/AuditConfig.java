package com.elioo.audit.config;

import java.time.Clock;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.elioo.audit.adapter.in.messaging.JdbcQuarantine;
import com.elioo.audit.core.messaging.MessagingProperties;
import com.elioo.audit.core.messaging.Quarantine;
import com.elioo.audit.store.AuditEventStore;

import tools.jackson.databind.json.JsonMapper;

/** The service's own properties, the quarantine the listeners' error handling uses, and the audit trail's store. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({AuditServiceProperties.class, MessagingProperties.class})
public class AuditConfig {

    @Bean
    public Quarantine quarantine(JdbcClient jdbcClient, JsonMapper jsonMapper, Clock clock) {
        return new JdbcQuarantine(jdbcClient, jsonMapper, clock);
    }

    @Bean
    public AuditEventStore auditEventStore(JdbcClient jdbcClient, JsonMapper jsonMapper, Clock clock) {
        return new AuditEventStore(jdbcClient, jsonMapper, clock);
    }
}
