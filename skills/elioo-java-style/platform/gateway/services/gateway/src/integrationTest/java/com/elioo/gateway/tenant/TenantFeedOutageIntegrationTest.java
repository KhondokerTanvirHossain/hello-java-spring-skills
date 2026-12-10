package com.elioo.gateway.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;

import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.kafka.KafkaContainer;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/** A Kafka outage after catch-up is noticed and logged once at its start and once at its end (R16, F3). */
class TenantFeedOutageIntegrationTest {

    private static final String TOPIC = "platform.tenant.v1";
    private static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.2.2");

    private final List<ILoggingEvent> events = new CopyOnWriteArrayList<>();
    private final AppenderBase<ILoggingEvent> lines = new AppenderBase<>() {
        @Override
        protected void append(ILoggingEvent event) {
            event.prepareForDeferredProcessing();
            events.add(event);
        }
    };

    @BeforeAll
    static void startKafka() throws Exception {
        KAFKA.start();
        Properties props = new Properties();
        props.put("bootstrap.servers", KAFKA.getBootstrapServers());
        try (AdminClient admin = AdminClient.create(props)) {
            admin.createTopics(List.of(new NewTopic(TOPIC, 1, (short) 1))).all().get();
        }
    }

    @AfterAll
    static void stopKafka() {
        KAFKA.stop();
    }

    private static void publish(String key, String value) throws InterruptedException, ExecutionException {
        Properties props = new Properties();
        props.put("bootstrap.servers", KAFKA.getBootstrapServers());
        props.put("key.serializer", StringSerializer.class.getName());
        props.put("value.serializer", StringSerializer.class.getName());
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(props)) {
            producer.send(new ProducerRecord<>(TOPIC, key, value)).get();
        }
    }

    private static String record(String slug) {
        return "{\"id\":\"" + slug + "\",\"name\":\"" + slug + "\",\"status\":\"active\",\"modes\":[\"realm\"],"
                + "\"identity\":{\"realm\":\"t-" + slug + "\"},\"hosts\":[],\"plan\":\"standard\","
                + "\"updatedAt\":\"2026-12-08T09:30:00Z\"}";
    }

    private long count(Level level) {
        return events.stream().filter(e -> e.getLevel() == level).count();
    }

    @Test
    void kafkaOutageAfterCatchUpIsLoggedOnce() throws Exception {
        publish("acme", record("acme"));
        TenantDirectory directory = new TenantDirectory(new SimpleMeterRegistry());
        TenancyProperties properties = new TenancyProperties(TOPIC, KAFKA.getBootstrapServers(), Map.of(), true,
                List.of(), new TenancyProperties.SignIn(false));
        TenantFeed feed = new TenantFeed(properties, directory, new SimpleMeterRegistry(), Duration.ofMillis(300));
        Logger logger = (Logger) LoggerFactory.getLogger(TenantFeed.class);
        feed.start();
        try {
            await().atMost(Duration.ofSeconds(30)).until(() -> directory.caughtUp() && directory.bySlug("acme").isPresent());
            lines.start();
            logger.addAppender(lines);
            var docker = DockerClientFactory.instance().client();
            docker.pauseContainerCmd(KAFKA.getContainerId()).exec();
            try {
                await().atMost(Duration.ofSeconds(30)).until(() -> count(Level.WARN) >= 1);
                // long enough for several more checks to fail: still one WARN
                Thread.sleep(8000);
                assertThat(count(Level.WARN)).isEqualTo(1);
                assertThat(events.stream().filter(e -> e.getLevel() == Level.WARN).findFirst().orElseThrow()
                        .getFormattedMessage()).contains(TOPIC).contains("cannot be read");
                assertThat(directory.caughtUp()).isTrue();
                assertThat(directory.bySlug("acme")).isPresent();
                assertThat(count(Level.INFO)).isZero();
            } finally {
                docker.unpauseContainerCmd(KAFKA.getContainerId()).exec();
            }
            await().atMost(Duration.ofSeconds(60)).until(() -> count(Level.INFO) >= 1);
            publish("afteroutage", record("afteroutage"));
            await().atMost(Duration.ofSeconds(30)).until(() -> directory.bySlug("afteroutage").isPresent());
            assertThat(count(Level.INFO)).isEqualTo(1);
            assertThat(count(Level.WARN)).isEqualTo(1);
            assertThat(events.stream().filter(e -> e.getLevel() == Level.INFO).findFirst().orElseThrow()
                    .getFormattedMessage()).contains(TOPIC).contains("readable again");
            long start = System.nanoTime();
            feed.stop();
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
        } finally {
            feed.stop();
            logger.detachAppender(lines);
        }
    }
}
