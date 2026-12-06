package com.elioo.audit.ingest;

import java.util.List;

import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

import com.elioo.audit.AuditApplication;
import com.elioo.audit.RunMode;
import com.elioo.audit.adapter.in.messaging.AuditEventListener;
import com.elioo.audit.config.AuditServiceProperties;
import com.elioo.audit.core.messaging.MessagingProperties;
import com.elioo.audit.store.AuditEventStore;
import com.elioo.audit.store.QuarantineStore;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;

/**
 * The audit ingest (GUIDE §17): the reader, the listener on the topics {@code elioo.audit.topics}
 * lists (none listed, no listener), the start-up check that refuses topics without messaging, and the
 * {@code audit.quarantine.records} gauge. The error handling the listener runs under is
 * {@code core.messaging}'s, with the quarantine as its recoverer.
 */
@Configuration(proxyBeanMethods = false)
public class IngestConfig {

    static final String QUARANTINE_RECORDS = "audit.quarantine.records";

    @Bean
    public AuditRecordReader auditRecordReader() {
        return new AuditRecordReader();
    }

    @Bean
    public IngestStartupCheck ingestStartupCheck(AuditServiceProperties audit, MessagingProperties messaging,
            Environment environment) {
        RunMode mode = RunMode.valueOf(environment.getProperty(AuditApplication.RUN_MODE_PROPERTY, RunMode.SERVICE.name()));
        return new IngestStartupCheck(audit.topics(), messaging.enabled(), mode);
    }

    @Bean
    @Conditional(AuditTopicsListed.class)
    public AuditEventListener auditEventListener(AuditServiceProperties audit, AuditRecordReader reader,
            AuditEventStore store, MeterRegistry registry) {
        return new AuditEventListener(listed(audit.topics()), reader, store, registry);
    }

    /** Read on every publish of the meters: a count of the table, which only grows. */
    @Bean
    public MeterBinder quarantineRecordsGauge(QuarantineStore quarantineStore) {
        return registry -> Gauge.builder(QUARANTINE_RECORDS, quarantineStore, QuarantineStore::count)
                .description("Records in audit_quarantine; anything above zero needs a look")
                .strongReference(true)
                .register(registry);
    }

    /** The non-blank entries, trimmed. */
    static List<String> listed(List<String> topics) {
        return topics.stream().map(String::strip).filter(topic -> !topic.isEmpty()).toList();
    }

    /** True when {@code elioo.audit.topics} lists at least one topic: a listener with none cannot start. */
    static final class AuditTopicsListed implements Condition {

        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            List<String> topics = Binder.get(context.getEnvironment())
                    .bind("elioo.audit.topics", Bindable.listOf(String.class))
                    .orElse(List.of());
            return !listed(topics).isEmpty();
        }
    }
}
