package com.elioo.audit.config;

import java.time.Clock;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

import com.elioo.audit.adapter.in.messaging.RecordQuarantine;
import com.elioo.audit.console.ConsoleAuditor;
import com.elioo.audit.console.TraceLinks;
import com.elioo.audit.core.messaging.MessagingProperties;
import com.elioo.audit.core.messaging.Quarantine;
import com.elioo.audit.store.ActivityQueries;
import com.elioo.audit.store.ActivityStore;
import com.elioo.audit.store.AuditEventStore;
import com.elioo.audit.store.AuditQueries;
import com.elioo.audit.store.JdbcKnownTenants;
import com.elioo.audit.store.KnownTenants;
import com.elioo.audit.store.QuarantineStore;

import io.micrometer.core.instrument.MeterRegistry;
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
    public Quarantine quarantine(QuarantineStore quarantineStore, MeterRegistry registry) {
        return new RecordQuarantine(quarantineStore, registry);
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

    /** The tenants the service has seen, which the platform-auditor's pick of a tenant must be one of (R8). */
    @Bean
    public KnownTenants knownTenants(JdbcClient jdbcClient) {
        return new JdbcKnownTenants(jdbcClient);
    }

    @Bean
    public ActivityStore activityStore(JdbcTemplate jdbcTemplate, Clock clock) {
        return new ActivityStore(jdbcTemplate, clock);
    }

    /** What the console's pages read; unused in a run mode. */
    @Bean
    public AuditQueries auditQueries(DataSource dataSource, PlatformTransactionManager transactionManager,
            JsonMapper jsonMapper) {
        return new AuditQueries(dataSource, transactionManager, jsonMapper);
    }

    @Bean
    public ActivityQueries activityQueries(DataSource dataSource, PlatformTransactionManager transactionManager) {
        return new ActivityQueries(dataSource, transactionManager);
    }

    /** Trace links on the console's pages, from {@code elioo.audit.trace-url-template}. */
    @Bean
    public TraceLinks traceLinks(AuditServiceProperties audit) {
        return new TraceLinks(audit.traceUrlTemplate());
    }
}
