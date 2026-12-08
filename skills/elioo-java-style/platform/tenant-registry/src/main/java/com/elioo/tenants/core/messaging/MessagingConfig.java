package com.elioo.tenants.core.messaging;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;

import javax.sql.DataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.ProducerListener;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.tenants.core.migrate.NotMigrating;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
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

    /** Every event's {@code ce_source} is {@code /<spring.application.name>}. */
    @Bean
    public OutboxEventFactory outboxEventFactory(JsonMapper jsonMapper, Clock clock,
            @Value("${spring.application.name}") String serviceName, TraceContextCodec traceContextCodec) {
        return new OutboxEventFactory(jsonMapper, clock, serviceName, traceContextCodec::capture);
    }

    @Bean
    public OutboxWriter outboxWriter(JdbcClient jdbcClient, OutboxEventFactory outboxEventFactory,
            JsonMapper jsonMapper, MessagingProperties messagingProperties) {
        return new OutboxWriter(jdbcClient, outboxEventFactory, jsonMapper, messagingProperties);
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
     * runs: a republisher reaches its repository, which cannot be made while the runner is.
     */
    @Bean
    @NotMigrating
    public RepublishRunner republishRunner(MessagingProperties messagingProperties,
            ObjectProvider<Republisher> republishers, ConfigurableApplicationContext context) {
        return new RepublishRunner(messagingProperties, republishers, context, System::exit);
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
     * The relay and what only it uses. The lock's connection is a driver connection on the
     * service's own {@code spring.datasource.*} settings, never one of Hikari's, its session named
     * {@code <service>-outbox-relay-lock}.
     */
    @Configuration(proxyBeanMethods = false)
    @NotMigrating
    @ConditionalOnProperty(name = {"elioo.messaging.enabled", "elioo.messaging.relay.enabled"}, havingValue = "true")
    static class Relay {

        @Bean
        public OutboxStore outboxStore(JdbcClient jdbcClient, TransactionTemplate transactionTemplate,
                MessagingProperties messagingProperties, Clock clock) {
            return new OutboxStore(jdbcClient, transactionTemplate, messagingProperties.outboxTable(), clock);
        }

        @Bean
        public RelayLock outboxRelayLock(MessagingProperties messagingProperties,
                @Value("${spring.application.name}") String serviceName,
                @Value("${spring.datasource.url}") String url,
                @Value("${spring.datasource.username}") String username,
                @Value("${spring.datasource.password:}") String password) throws SQLException {
            DataSource unpooled = new SimpleDriverDataSource(DriverManager.getDriver(url), url, username, password);
            return new RelayLock(unpooled, messagingProperties.lockId(serviceName), serviceName + LOCK_SESSION_SUFFIX);
        }

        @Bean
        public OutboxSender outboxSender(KafkaTemplate<String, String> kafkaTemplate,
                TraceContextCodec traceContextCodec) {
            return new OutboxSender(kafkaTemplate, traceContextCodec);
        }

        @Bean
        public OutboxMetrics outboxMetrics(MeterRegistry meterRegistry, Clock clock) {
            return new OutboxMetrics(meterRegistry, clock);
        }

        @Bean
        public OutboxRelay outboxRelay(OutboxStore outboxStore, RelayLock outboxRelayLock, OutboxSender outboxSender,
                OutboxMetrics outboxMetrics, MessagingProperties messagingProperties, Clock clock) {
            return new OutboxRelay(outboxStore, outboxRelayLock, outboxSender, outboxMetrics, messagingProperties, clock);
        }
    }
}
