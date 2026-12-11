package com.elioo.appointment.core.messaging;

import java.time.Clock;
import java.util.Optional;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.ProducerListener;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.reactive.TransactionalOperator;

import com.elioo.appointment.core.config.DatabaseAliases;
import com.elioo.appointment.core.config.DatabaseAliasesCondition;
import com.elioo.appointment.core.migrate.NotMigrating;
import com.elioo.appointment.core.security.TenantContext;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.spi.ConnectionFactory;
import tools.jackson.databind.json.JsonMapper;

/**
 * The messaging layer (GUIDE §16, accepted: P50): {@code elioo.messaging.*}, the outbox events and
 * their writer, the relay, and republish as a run mode. The writer exists whether or not
 * {@code elioo.messaging.enabled} is on: the outbox fills in the writer's transaction either way,
 * and only the Kafka I/O waits for the switch. Everything that reads or cleans
 * {@code outbox_event} on its own ({@link Relay}) needs both {@code elioo.messaging.enabled} and
 * {@code elioo.messaging.relay.enabled}: a consume-only service has no outbox table and switches
 * the relay off. A run that republishes a topic starts neither the relay nor a listener.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(MessagingProperties.class)
public class MessagingConfig {

    /** The lock session's {@code application_name} is {@code <service>-outbox-relay-lock}. */
    static final String LOCK_SESSION_SUFFIX = "-outbox-relay-lock";

    @Bean
    public TraceContextCodec traceContextCodec(Tracer tracer, Propagator propagator) {
        return new TraceContextCodec(tracer, propagator);
    }

    /**
     * Every event's {@code ce_source} is {@code /<spring.application.name>}; with a tenant bound (P51) its key starts
     * with the tenant and its {@code tenant-id} header names it. The factory runs inside {@link OutboxWriter}, which
     * restores the subscriber's context as thread-locals around it, the tenant's ({@code TenantContext}) among them: the
     * tenant is read there, from the thread.
     */
    @Bean
    public OutboxEventFactory outboxEventFactory(JsonMapper jsonMapper, Clock clock,
            @Value("${spring.application.name}") String serviceName, TraceContextCodec traceContextCodec) {
        return new OutboxEventFactory(jsonMapper, clock, serviceName, traceContextCodec::capture,
                () -> Optional.ofNullable(TenantContext.accessor().getValue()));
    }

    @Bean
    public OutboxWriter outboxWriter(DatabaseClient databaseClient, OutboxEventFactory outboxEventFactory,
            JsonMapper jsonMapper, MessagingProperties messagingProperties) {
        return new OutboxWriter(databaseClient, outboxEventFactory, jsonMapper, messagingProperties);
    }

    /** One WARN at start-up when {@code elioo.messaging.enabled} is false: the outbox fills, nothing is sent. */
    @Bean
    public MessagingOffWarning messagingOffWarning(MessagingProperties messagingProperties) {
        return new MessagingOffWarning(messagingProperties);
    }

    /**
     * No Kafka send logs its record: Boot's default listener logs a failed send's key and value at
     * ERROR, and a value is the entity's data. The relay logs each failed send itself, once, naming
     * its topic, key, event id and seq (spec §5.5).
     */
    @Bean
    public ProducerListener<Object, Object> outboxProducerListener() {
        return new ProducerListener<>() { };
    }

    /**
     * A run started with {@code --elioo.messaging.republish=<topic>} writes that topic's live
     * entities to the outbox, then exits ({@link RepublishRunner}). Every {@link Republisher} bean
     * is a topic it can republish; a service may have none. The runner takes them only when it
     * runs: a republisher reaches its repository, which cannot be made while the runner is. With
     * tenancy ({@link RepublishTenants}, P51) it runs once per tenant.
     */
    @Bean
    @NotMigrating
    public RepublishRunner republishRunner(MessagingProperties messagingProperties,
            ObjectProvider<Republisher> republishers, ObjectProvider<RepublishTenants> republishTenants,
            ConfigurableApplicationContext context) {
        return new RepublishRunner(messagingProperties, republishers, republishTenants, context, System::exit);
    }

    /**
     * In a run that republishes a topic no listener container starts: every factory, container
     * bean and {@code @KafkaListener} container is switched off before anything starts it. Static:
     * a post-processor is made before the beans it processes.
     */
    @Bean
    public static ListenersOffWhenRepublishing listenersOffWhenRepublishing(Environment environment) {
        return new ListenersOffWhenRepublishing(environment);
    }

    /**
     * The relay and what only it uses. The lock's connection comes from the pool's own factory
     * ({@code ConnectionPool#unwrap()}), outside the pool, its session named
     * {@code <service>-outbox-relay-lock}. A service with several databases (P51, R9: the tenancy
     * layer's {@link DatabaseAliases}) has one relay per database instead, in {@link OutboxRelays},
     * each lock on its own database's pool's factory.
     */
    @Configuration(proxyBeanMethods = false)
    @NotMigrating
    @ConditionalOnProperty(name = {"elioo.messaging.enabled", "elioo.messaging.relay.enabled"}, havingValue = "true")
    static class Relay {

        @Bean
        @Conditional(DatabaseAliasesCondition.Absent.class)
        public OutboxStore outboxStore(DatabaseClient databaseClient, TransactionalOperator transactionalOperator,
                MessagingProperties messagingProperties, Clock clock) {
            return new OutboxStore(databaseClient, transactionalOperator, messagingProperties.outboxTable(), clock);
        }

        @Bean
        @Conditional(DatabaseAliasesCondition.Absent.class)
        public RelayLock outboxRelayLock(ConnectionFactory connectionFactory, MessagingProperties messagingProperties,
                @Value("${spring.application.name}") String serviceName) {
            ConnectionFactory unpooled = connectionFactory instanceof ConnectionPool pool ? pool.unwrap() : connectionFactory;
            return new RelayLock(unpooled, messagingProperties.lockId(serviceName), serviceName + LOCK_SESSION_SUFFIX);
        }

        @Bean
        public OutboxSender outboxSender(KafkaTemplate<String, String> kafkaTemplate,
                TraceContextCodec traceContextCodec) {
            return new OutboxSender(kafkaTemplate, traceContextCodec);
        }

        @Bean
        @Conditional(DatabaseAliasesCondition.Absent.class)
        public OutboxMetrics outboxMetrics(MeterRegistry meterRegistry, Clock clock) {
            return new OutboxMetrics(meterRegistry, clock);
        }

        @Bean
        @Conditional(DatabaseAliasesCondition.Absent.class)
        public OutboxRelay outboxRelay(OutboxStore outboxStore, RelayLock outboxRelayLock, OutboxSender outboxSender,
                OutboxMetrics outboxMetrics, MessagingProperties messagingProperties, Clock clock) {
            return new OutboxRelay(outboxStore, outboxRelayLock, outboxSender, outboxMetrics, messagingProperties, clock);
        }

        /** One relay per database alias, each on its own database (P51, R9). */
        @Bean
        @Conditional(DatabaseAliasesCondition.Present.class)
        public OutboxRelays outboxRelays(DatabaseAliases databaseAliases, DatabaseClient databaseClient,
                TransactionalOperator transactionalOperator, MessagingProperties messagingProperties,
                OutboxSender outboxSender, MeterRegistry meterRegistry, Clock clock,
                @Value("${spring.application.name}") String serviceName) {
            return OutboxRelays.perDatabase(databaseAliases, databaseClient, transactionalOperator, messagingProperties,
                    outboxSender, meterRegistry, clock, serviceName);
        }
    }
}
