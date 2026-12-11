package com.elioo.appointment.integration.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.kafka.core.KafkaTemplate;

import com.elioo.appointment.core.tenancy.KafkaTenantSource;
import com.elioo.appointment.core.tenancy.TenantDirectory;
import com.elioo.appointment.core.tenancy.TenantDirectoryHealth;
import com.elioo.appointment.core.tenancy.TenantRecord;
import com.elioo.appointment.integration.messaging.AbstractMessagingIntegrationTest;

/**
 * The directory's Kafka source against a real broker (P51, R2). Each test reads a topic of its own,
 * so a record another test wrote is never in the way. The consumer has no group: it assigns every
 * partition and reads each from its start, so every instance holds the whole directory.
 */
@DisplayName("Tenant directory from Kafka")
class KafkaTenantSourceIntegrationTest extends AbstractMessagingIntegrationTest {

    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final long SEND_SECONDS = 10;
    private static final int PARTITIONS = 6;

    @Autowired
    private KafkaProperties kafkaProperties;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    private final List<KafkaTenantSource> sources = new ArrayList<>();

    @AfterEach
    void stopSources() {
        sources.forEach(KafkaTenantSource::stop);
    }

    private static String topic() {
        return "tenant-directory-" + UUID.randomUUID() + ".v1";
    }

    private static String tenant(String id) {
        return """
                {"id": "%s", "name": "%s", "status": "active", "modes": ["realm"],
                 "identity": {"realm": "t-%s", "organizationId": null, "clientIds": []},
                 "hosts": [], "placements": {"meds": {"database": "shared-1", "schema": "t_%s"}},
                 "offboarding": {"exportRequired": false, "graceDays": 0, "dataRetentionDays": 0, "auditRetention": "with-data"},
                 "plan": "standard", "limits": {"requestsPerSecond": 10}, "updatedAt": "2026-12-08T10:00:00Z"}
                """.formatted(id, id, id, id);
    }

    private void send(String topic, String id) throws Exception {
        kafkaTemplate.send(topic, id, tenant(id)).get(SEND_SECONDS, TimeUnit.SECONDS);
    }

    private void sendToPartition(String topic, int partition, String id) throws Exception {
        kafkaTemplate.send(topic, partition, id, tenant(id)).get(SEND_SECONDS, TimeUnit.SECONDS);
    }

    /** The service's own consumer settings (group id and all), as the config hands them to the source. */
    private KafkaTenantSource source(String topic, TenantDirectory directory) {
        Map<String, Object> properties = new HashMap<>(kafkaProperties.buildConsumerProperties());
        KafkaTenantSource source = new KafkaTenantSource(properties, topic, directory);
        sources.add(source);
        return source;
    }

    @Test
    @DisplayName("is out of service until the topic has been read to its end, then up with the tenant count")
    void readsToTheEndBeforeReady() throws Exception {
        String topic = topic();
        ensureTopic(topic, true);
        send(topic, "alpha");
        send(topic, "beta");
        send(topic, "north-clinic");
        TenantDirectory directory = new TenantDirectory();
        TenantDirectoryHealth health = new TenantDirectoryHealth(directory);

        source(topic, directory).start();

        await().atMost(WAIT).untilAsserted(() -> {
            assertThat(health.health().getStatus()).isEqualTo(Status.UP);
            assertThat(health.health().getDetails()).containsEntry("tenants", 3);
        });
        assertThat(directory.find("north-clinic")).map(TenantRecord::id).contains("north-clinic");
    }

    @Test
    @DisplayName("stays out of service while the topic does not exist, and comes up once it does and is read")
    void notReadyWhileBehind() throws Exception {
        String topic = topic();
        TenantDirectory directory = new TenantDirectory();
        TenantDirectoryHealth health = new TenantDirectoryHealth(directory);

        source(topic, directory).start();

        await().during(Duration.ofSeconds(4)).atMost(Duration.ofSeconds(8))
                .untilAsserted(() -> assertThat(health.health().getStatus()).isEqualTo(Status.OUT_OF_SERVICE));
        ensureTopic(topic, true);
        send(topic, "alpha");
        await().atMost(WAIT).untilAsserted(() -> assertThat(health.health().getStatus()).isEqualTo(Status.UP));
        assertThat(directory.find("alpha")).isPresent();
    }

    @Test
    @DisplayName("a record written after the start reaches the directory within seconds")
    void laterRecordArrivesWithinSeconds() throws Exception {
        String topic = topic();
        ensureTopic(topic, true);
        send(topic, "alpha");
        TenantDirectory directory = new TenantDirectory();
        source(topic, directory).start();
        await().atMost(WAIT).until(directory::caughtUp);

        send(topic, "delta");

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(directory.find("delta")).isPresent());
        assertThat(directory.all()).hasSize(2);
    }

    @Test
    @DisplayName("two sources each hold the records of all six partitions")
    void everyInstanceReadsAllPartitions() throws Exception {
        String topic = topic();
        ensureTopic(topic, true);
        for (int partition = 0; partition < PARTITIONS; partition++) {
            sendToPartition(topic, partition, "tenant-" + partition);
        }
        TenantDirectory first = new TenantDirectory();
        TenantDirectory second = new TenantDirectory();

        source(topic, first).start();
        source(topic, second).start();

        await().atMost(WAIT).until(() -> first.caughtUp() && second.caughtUp());
        List<String> expected = List.of("tenant-0", "tenant-1", "tenant-2", "tenant-3", "tenant-4", "tenant-5");
        assertThat(first.all()).extracting(TenantRecord::id).containsExactlyInAnyOrderElementsOf(expected);
        assertThat(second.all()).extracting(TenantRecord::id).containsExactlyInAnyOrderElementsOf(expected);
    }

    @Test
    @DisplayName("a topic that exists but holds no record is caught up at once, and the health is up with no tenants")
    void emptyTopicIsCaughtUpImmediately() throws Exception {
        String topic = topic();
        ensureTopic(topic, true);
        TenantDirectory directory = new TenantDirectory();
        TenantDirectoryHealth health = new TenantDirectoryHealth(directory);

        source(topic, directory).start();

        await().atMost(WAIT).until(directory::caughtUp);
        assertThat(health.health().getStatus()).isEqualTo(Status.UP);
        assertThat(health.health().getDetails()).containsEntry("tenants", 0);
    }

    @Test
    @DisplayName("stop ends the reading thread even while the topic is still missing")
    void stopEndsTheThread() {
        // Other sources may be reading in this JVM (a cached test context, a migrate run): this source's thread is the
        // one that was not there before it started.
        Set<Thread> before = readingThreads();
        TenantDirectory directory = new TenantDirectory();
        KafkaTenantSource source = source(topic(), directory);
        source.start();
        Thread reading = await().atMost(Duration.ofSeconds(5)).until(() -> readingThreads().stream()
                .filter(thread -> !before.contains(thread)).findFirst().orElse(null), Objects::nonNull);

        source.stop();

        assertThat(source.isRunning()).isFalse();
        await().atMost(Duration.ofSeconds(3)).until(() -> !reading.isAlive());
    }

    private static Set<Thread> readingThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> thread.isAlive() && KafkaTenantSource.THREAD_NAME.equals(thread.getName()))
                .collect(Collectors.toSet());
    }
}
