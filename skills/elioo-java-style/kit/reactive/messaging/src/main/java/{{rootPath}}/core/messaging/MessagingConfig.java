package {{root}}.core.messaging;

import java.time.Clock;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.r2dbc.core.DatabaseClient;

import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import tools.jackson.databind.json.JsonMapper;

/**
 * The messaging layer (GUIDE §16, accepted: P50): {@code elioo.messaging.*}, the outbox events and
 * their writer. The writer exists whether or not {@code elioo.messaging.enabled} is on: the outbox
 * fills in the writer's transaction either way, and only the Kafka I/O waits for the switch.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(MessagingProperties.class)
public class MessagingConfig {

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
    public OutboxWriter outboxWriter(DatabaseClient databaseClient, OutboxEventFactory outboxEventFactory,
            JsonMapper jsonMapper, MessagingProperties messagingProperties) {
        return new OutboxWriter(databaseClient, outboxEventFactory, jsonMapper, messagingProperties);
    }
}
