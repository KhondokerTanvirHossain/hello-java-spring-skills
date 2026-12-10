package com.elioo.appointment.core.audit;

import java.time.Clock;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;

import com.elioo.appointment.core.messaging.MessagingProperties;
import com.elioo.appointment.core.messaging.OutboxWriter;
import com.elioo.appointment.core.messaging.TraceContextCodec;
import com.elioo.appointment.core.security.TenantContext;

import io.micrometer.tracing.Tracer;
import tools.jackson.databind.json.JsonMapper;

/**
 * The audit trail (GUIDE §17, accepted: P46): {@code elioo.audit.*} and, only with
 * {@code elioo.audit.enabled=true}, the event factory and {@link AuditOutbox}. With audit off there
 * is no {@code AuditOutbox} bean, so a service that injects it fails to start rather than
 * silently recording nothing.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({AuditProperties.class, MessagingProperties.class})
public class AuditConfig {

    @Bean
    public AuditStartupCheck auditStartupCheck(AuditProperties auditProperties,
            MessagingProperties messagingProperties) {
        return new AuditStartupCheck(auditProperties, messagingProperties);
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "elioo.audit.enabled", havingValue = "true")
    static class Enabled {

        @Bean
        @DependsOn("auditStartupCheck")
        public AuditEventFactory auditEventFactory(Clock clock, JsonMapper jsonMapper,
                @Value("${spring.application.name}") String serviceName, AuditProperties auditProperties) {
            return new AuditEventFactory(clock, jsonMapper, serviceName, auditProperties.serviceVersion(),
                    () -> Optional.ofNullable(TenantContext.accessor().getValue()));
        }

        @Bean
        @DependsOn("auditStartupCheck")
        public AuditOutbox auditOutbox(OutboxWriter outboxWriter, AuditEventFactory auditEventFactory,
                AuditProperties auditProperties, TraceContextCodec traceContextCodec, Tracer tracer,
                JsonMapper jsonMapper, @Value("${spring.application.name}") String serviceName) {
            return new AuditOutbox(outboxWriter, auditEventFactory, auditProperties, traceContextCodec, tracer,
                    jsonMapper, serviceName);
        }
    }
}
