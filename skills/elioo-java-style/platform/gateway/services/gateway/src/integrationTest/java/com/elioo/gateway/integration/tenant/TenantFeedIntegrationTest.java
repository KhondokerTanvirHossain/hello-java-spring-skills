package com.elioo.gateway.integration.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ExecutionException;

import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.kafka.KafkaContainer;

import com.elioo.gateway.tenant.TenancyProperties;
import com.elioo.gateway.tenant.TenantDirectory;
import com.elioo.gateway.tenant.TenantFeed;
import com.elioo.gateway.tenant.TenantRegistryHealthIndicator;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/** The tenant feed against a real broker: the whole application on one topic, and bare feeds on topics of their own. */
@TestPropertySource(properties = {
    "elioo.gateway.tenancy.feed-enabled=true",
    "management.endpoint.health.show-components=always",
    "management.endpoint.health.show-details=always"
})
class TenantFeedIntegrationTest extends AbstractTenancyIntegrationTest {

    private static final String TOPIC = "platform.tenant.v1";
    private static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.2.2");

    @AfterAll
    static void stopKafka() {
        KAFKA.stop();
    }

    @DynamicPropertySource
    static void feed(DynamicPropertyRegistry r) {
        KAFKA.start();
        createTopic(TOPIC);
        r.add("elioo.gateway.tenancy.bootstrap-servers", KAFKA::getBootstrapServers);
    }

    @BeforeEach
    void ready() {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> management().get()
                .uri("/actuator/health/readiness").exchange().expectStatus().isOk());
    }

    private static void createTopic(String topic) {
        Properties props = new Properties();
        props.put("bootstrap.servers", KAFKA.getBootstrapServers());
        try (AdminClient admin = AdminClient.create(props)) {
            admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1))).all().get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void publish(String topic, String key, String value) {
        Properties props = new Properties();
        props.put("bootstrap.servers", KAFKA.getBootstrapServers());
        props.put("key.serializer", StringSerializer.class.getName());
        props.put("value.serializer", StringSerializer.class.getName());
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(props)) {
            producer.send(new ProducerRecord<>(topic, key, value)).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String record(String slug) {
        return "{\"id\":\"" + slug + "\",\"name\":\"" + slug + "\",\"status\":\"active\",\"modes\":[\"realm\"],"
                + "\"identity\":{\"realm\":\"t-" + slug + "\"},\"hosts\":[],\"plan\":\"standard\","
                + "\"updatedAt\":\"2026-12-08T09:30:00Z\"}";
    }

    private static TenancyProperties propertiesFor(String topic) {
        return new TenancyProperties(topic, KAFKA.getBootstrapServers(), Map.of(), true, List.of(),
                new TenancyProperties.SignIn(false));
    }

    @Test
    void notReadyUntilCaughtUp() {
        String topic = "it-three-" + UUID.randomUUID();
        createTopic(topic);
        for (String slug : List.of("one", "two", "three")) {
            publish(topic, slug, record(slug));
        }
        TenantDirectory own = new TenantDirectory(new SimpleMeterRegistry());
        TenantRegistryHealthIndicator indicator = new TenantRegistryHealthIndicator(own);
        TenantFeed feed = new TenantFeed(propertiesFor(topic), own, new SimpleMeterRegistry());
        assertThat(indicator.health().getStatus().getCode()).isEqualTo("OUT_OF_SERVICE");
        feed.start();
        try {
            await().atMost(Duration.ofSeconds(30)).until(() -> "UP".equals(indicator.health().getStatus().getCode()));

            assertThat(indicator.health().getDetails()).containsEntry("tenants", 3);
            assertThat(own.bySlug("one")).isPresent();
            assertThat(own.bySlug("two")).isPresent();
            assertThat(own.bySlug("three")).isPresent();
        } finally {
            feed.stop();
        }
    }

    @Test
    void emptyTopicIsCaughtUpAtOnce() {
        String topic = "it-empty-" + UUID.randomUUID();
        createTopic(topic);
        TenantDirectory own = new TenantDirectory(new SimpleMeterRegistry());
        TenantFeed feed = new TenantFeed(propertiesFor(topic), own, new SimpleMeterRegistry());
        feed.start();
        try {
            await().atMost(Duration.ofSeconds(30)).until(own::caughtUp);

            assertThat(own.size()).isZero();
        } finally {
            feed.stop();
        }
    }

    @Test
    void readinessReportsTheTenantCount() {
        publish(TOPIC, "counted", record("counted"));
        await().atMost(Duration.ofSeconds(10)).until(() -> directory.bySlug("counted").isPresent());

        management().get().uri("/actuator/health/readiness").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.status").isEqualTo("UP")
                .jsonPath("$.components.tenantRegistry.status").isEqualTo("UP")
                .jsonPath("$.components.tenantRegistry.details.tenants").isNumber();
    }

    @Test
    void laterRecordsArrive() {
        publish(TOPIC, "later", record("later"));

        await().atMost(Duration.ofSeconds(5)).until(() -> directory.bySlug("later").isPresent());
        assertThat(directory.byRealm("t-later")).isPresent();
    }

    @Test
    void tombstoneRemoves() {
        publish(TOPIC, "gone", record("gone"));
        await().atMost(Duration.ofSeconds(5)).until(() -> directory.bySlug("gone").isPresent());

        publish(TOPIC, "gone", null);

        await().atMost(Duration.ofSeconds(5)).until(() -> directory.bySlug("gone").isEmpty());
    }

    @Test
    void kafkaDownAfterCatchUpKeepsServing() throws InterruptedException {
        publish(TOPIC, "acme", record("acme"));
        await().atMost(Duration.ofSeconds(10)).until(() -> directory.bySlug("acme").isPresent());
        var docker = DockerClientFactory.instance().client();
        docker.pauseContainerCmd(KAFKA.getContainerId()).exec();
        try {
            Thread.sleep(6000);

            management().get().uri("/actuator/health/readiness").exchange().expectStatus().isOk()
                    .expectBody().jsonPath("$.status").isEqualTo("UP");
            assertThat(directory.bySlug("acme")).isPresent();
        } finally {
            docker.unpauseContainerCmd(KAFKA.getContainerId()).exec();
        }
        publish(TOPIC, "afteroutage", record("afteroutage"));
        await().atMost(Duration.ofSeconds(30)).until(() -> directory.bySlug("afteroutage").isPresent());
    }

    @Test
    void noConsumerGroupIsCreated() throws Exception {
        publish(TOPIC, "grouped", record("grouped"));
        await().atMost(Duration.ofSeconds(10)).until(() -> directory.bySlug("grouped").isPresent());
        Properties props = new Properties();
        props.put("bootstrap.servers", KAFKA.getBootstrapServers());
        try (AdminClient admin = AdminClient.create(props)) {
            assertThat(admin.listConsumerGroups().all().get()).isEmpty();
        }
    }
}
