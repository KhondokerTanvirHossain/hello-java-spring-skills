package com.elioo.appointment.integration.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.transaction.reactive.TransactionalOperator;

import com.elioo.appointment.core.messaging.CloudEventHeaders;
import com.elioo.appointment.core.messaging.EventKey;
import com.elioo.appointment.core.messaging.TopicName;
import com.elioo.appointment.core.security.TenantContext;
import com.elioo.appointment.core.tenancy.RemovedTenantException;
import com.elioo.appointment.core.tenancy.TenantDirectory;
import com.elioo.appointment.core.tenancy.TenantSource;
import com.elioo.appointment.core.util.Ids;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;
import com.elioo.appointment.integration.messaging.AbstractMessagingIntegrationTest;
import com.elioo.appointment.integration.security.TestJwts;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Nothing is served for a tenant before the tenant directory has caught up (P51, R2, R3): the web server and the Kafka
 * listeners start with the service, before the directory has been read to the end of {@code platform.tenant.v1}, and a
 * record the directory holds by then may be one whose {@code removed} record is still to come. Readiness keeps traffic
 * away (the {@code tenantRegistry} indicator); these hold for what comes anyway. Here the directory's source never reads
 * ({@code tenantSource} is replaced by one that only says it runs), so the tests fill the directory and mark it caught up
 * themselves. Until it has caught up: a tenant route is 503 {@code TENANT_NOT_READY}, by the shared issuer's token or a
 * realm's; a tenant transaction is refused {@code TENANT_NOT_READY}; and a record of a service topic is retried in place
 * ({@code TENANT_NOT_READY} is transient) with its listener never run. Once it has: each is answered as the latest
 * record says.
 *
 * <p>The class runs in the isolation the service is built with: {@code schema}, or {@code rls}, where the tenant
 * transaction test is skipped (no placement, no routing). The tests run in order, and the last one marks the directory
 * caught up, which nothing undoes; the context is closed after the class, so no other test meets a directory that never
 * reads. The servlet stack's test of the same name asks the same questions and expects the same answers.
 */
@DisplayName("Before the tenant directory has caught up")
@Import({TenantProbeRoute.class, TenantDirectoryCatchUpIntegrationTest.Wiring.class})
@TestPropertySource(properties = {
    "elioo.test.context=directory-catch-up",
    "elioo.tenancy.issuer-base=http://test-issuer/realms/",
    "spring.security.oauth2.resourceserver.jwt.issuer-uri=http://test-issuer"
})
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DirtiesContext
class TenantDirectoryCatchUpIntegrationTest extends AbstractMessagingIntegrationTest {

    private static final String TOPIC = KeyListener.TOPIC;
    private static final String TENANT_PATH = TenantProbeRoute.TENANT_PATH;
    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final long SEND_SECONDS = 10;

    /** The directory's source in this context: it never reads, and never marks the directory caught up. */
    @TestBean
    private TenantSource tenantSource;

    @Autowired
    private TenantDirectory directory;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    private TransactionalOperator transaction;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private KeyListener listener;

    @Value("${spring.application.name}")
    private String service;

    /** The {@code tenantSource} bean of this context ({@link TestBean}). */
    static TenantSource tenantSource() {
        return new Unread();
    }

    /** A source that only says it runs: the directory holds what a test applies, and is caught up when a test says. */
    private static final class Unread implements TenantSource {

        private volatile boolean running;

        @Override
        public void start() {
            running = true;
        }

        @Override
        public void stop() {
            running = false;
        }

        @Override
        public boolean isRunning() {
            return running;
        }
    }

    /** A tenant record, as {@code platform.tenant.v1} carries it; placed in this service's context unless removed. */
    private void tenant(String id, String status, String updatedAt) {
        String placements = "removed".equals(status) ? "{}"
                : "{\"%s\": {\"database\": \"shared-1\", \"schema\": \"t_%s\"}}".formatted(TenancySql.CONTEXT, id);
        directory.apply(id, """
                {"id": "%s", "name": "%s", "status": "%s", "modes": ["realm", "organization"],
                 "identity": {"realm": "t-%s", "organizationId": null, "clientIds": []},
                 "hosts": [], "placements": %s,
                 "offboarding": {"exportRequired": false, "graceDays": 0, "dataRetentionDays": 0, "auditRetention": "with-data"},
                 "plan": "standard", "limits": {"requestsPerSecond": 10}, "updatedAt": "%s"}
                """.formatted(id, id, status, id, placements, updatedAt));
    }

    private void expectNotReady(String token) {
        webTestClient.get().uri(TENANT_PATH)
                .headers(headers -> headers.setBearerAuth(token))
                .exchange()
                .expectStatus().isEqualTo(503)
                .expectHeader().valueEquals("Retry-After", "5")
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("TENANT_NOT_READY");
    }

    private void expectServed(String token, String tenant) {
        webTestClient.get().uri(TENANT_PATH)
                .headers(headers -> headers.setBearerAuth(token))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.tenant").isEqualTo(tenant);
    }

    /** Sends {@code tenant}'s change of {@code id}, keyed {@code <tenant>:<id>}, with its {@code tenant-id} header. */
    private String send(String tenant, UUID id) {
        String key = new EventKey(tenant, id).value();
        ProducerRecord<String, String> record = new ProducerRecord<>(TOPIC, key, "{}");
        record.headers().add(CloudEventHeaders.ID, Ids.newId().toString().getBytes(StandardCharsets.UTF_8));
        record.headers().add(CloudEventHeaders.TENANT_ID, tenant.getBytes(StandardCharsets.UTF_8));
        kafkaTemplate.send(record).orTimeout(SEND_SECONDS, TimeUnit.SECONDS).join();
        return key;
    }

    private double transientRetries() {
        return meterRegistry.get("elioo.messaging.retries").tag("kind", "transient").counter().count();
    }

    private static String header(ConsumerRecord<String, String> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    /** Every {@link AppException}'s code in the failure's cause chain. */
    private static List<ErrorCode> errorCodes(Throwable failure) {
        List<ErrorCode> codes = new ArrayList<>();
        for (Throwable cause = failure; cause != null && codes.size() < 10; cause = cause.getCause()) {
            if (cause instanceof AppException app) {
                codes.add(app.getErrorCode());
            }
        }
        return codes;
    }

    @Test
    @Order(1)
    @DisplayName("a tenant the directory holds as active is 503 TENANT_NOT_READY on a tenant route, by the shared issuer's token and by its realm's")
    void tenantRouteIsNotReady() {
        tenant("alpha", "active", "2026-12-08T09:00:00Z");
        assertThat(directory.caughtUp()).isFalse();

        expectNotReady(TestJwts.tenantToken("user-a", "alpha", "organization", "KIT-A"));
        expectNotReady(TestJwts.tenantToken("user-a", "alpha", "realm", "KIT-A"));
    }

    @Test
    @Order(2)
    @EnabledIf(value = "com.elioo.appointment.integration.TestTenancy#placesTenants",
            disabledReason = "The tenant data path: identity-only tenancy (isolation=rls) places no tenant (R20)")
    @DisplayName("a tenant transaction for a tenant the directory places is refused TENANT_NOT_READY")
    void tenantTransactionIsNotReady() {
        tenant("alpha", "active", "2026-12-08T09:00:00Z");

        assertThatThrownBy(() -> databaseClient.sql("SELECT 1").map(row -> row.get(0, Integer.class)).one()
                .as(transaction::transactional)
                .contextWrite(TenantContext.with("alpha"))
                .block())
                .satisfies(refused -> assertThat(errorCodes(refused)).contains(ErrorCode.TENANT_NOT_READY));
    }

    @Test
    @Order(3)
    @DisplayName("a record waits in place, its listener never run; once caught up, an active tenant's is applied in its tenant and a tenant read as removed meanwhile is dead-lettered")
    void recordsWaitUntilTheDirectoryHasCaughtUp() {
        tenant("alpha", "active", "2026-12-08T09:00:00Z");
        tenant("iota", "active", "2026-12-08T09:00:00Z");
        String deadLetters = TopicName.deadLetter(service, TOPIC);
        double retriesBefore = transientRetries();

        String alphaKey = send("alpha", Ids.newId());
        String iotaKey = send("iota", Ids.newId());

        await().atMost(WAIT).until(() -> transientRetries() >= retriesBefore + 2);
        assertThat(listener.tenants()).as("no record applied before the directory has caught up").isEmpty();

        tenant("iota", "removed", "2026-12-09T09:00:00Z");
        directory.markCaughtUp();

        await().atMost(Duration.ofSeconds(90)).untilAsserted(() ->
                assertThat(listener.tenants()).containsEntry(alphaKey, "alpha"));
        List<ConsumerRecord<String, String>> letters = new ArrayList<>();
        await().atMost(Duration.ofSeconds(90)).until(() -> {
            letters.clear();
            consumeAll(deadLetters, Integer.MAX_VALUE, Duration.ofSeconds(1)).stream()
                    .filter(letter -> iotaKey.equals(letter.key())).forEach(letters::add);
            return !letters.isEmpty();
        });
        assertThat(letters).singleElement().satisfies(letter -> assertThat(header(letter, KafkaHeaders.DLT_EXCEPTION_FQCN))
                .isEqualTo(RemovedTenantException.class.getName()));
        assertThat(listener.tenants()).as("the removed tenant's listener never ran").doesNotContainKey(iotaKey);
        expectServed(TestJwts.tenantToken("user-a", "alpha", "organization", "KIT-A"), "alpha");
        expectServed(TestJwts.tenantToken("user-a", "alpha", "realm", "KIT-A"), "alpha");
    }

    /**
     * A listener of a service topic in miniature: it records each record's key with the tenant bound on its thread
     * ({@code TenantRecordInterceptor} binds it), and writes nothing. Its own topic and group, so only this context reads
     * them.
     */
    static final class KeyListener {

        static final String TOPIC = "kit.tenant-catch-up-probe.v1";

        private final Map<String, String> tenants = new ConcurrentHashMap<>();

        @KafkaListener(topics = TOPIC, groupId = "kit-tenant-catch-up-probe")
        void onRecord(ConsumerRecord<String, String> record) {
            tenants.put(record.key(), TenantContext.current().block().orElse("none"));
        }

        Map<String, String> tenants() {
            return tenants;
        }
    }

    /** Creates the probe topic and its dead-letter topic, then the listener: its container subscribes to a topic that exists. */
    @TestConfiguration(proxyBeanMethods = false)
    static class Wiring {

        @Bean
        KeyListener tenantCatchUpKeyListener(@Value("${spring.application.name}") String service) {
            ensureTopic(TOPIC, true);
            ensureTopic(TopicName.deadLetter(service, TOPIC), false);
            return new KeyListener();
        }
    }
}
