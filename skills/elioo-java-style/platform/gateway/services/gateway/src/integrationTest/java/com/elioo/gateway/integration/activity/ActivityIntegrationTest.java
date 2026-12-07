package com.elioo.gateway.integration.activity;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.ProducerInterceptor;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.testcontainers.kafka.KafkaContainer;

import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;

/** One record per request on gateway.activity.v1, read back from a real broker. */
@TestPropertySource(properties = "elioo.gateway.activity.kafka.interceptor.classes="
        + "com.elioo.gateway.integration.activity.ActivityIntegrationTest$ThreadRecorder")
class ActivityIntegrationTest extends AbstractGatewayIntegrationTest {

    private static final String TOPIC = "gateway.activity.v1";
    private static final String PATH = "/api/v2/appointment/patient/bookings/3f9c1e0a-1b2c-4d5e-8f90-123456789abc";
    private static final String PUBLIC_PATH = "/api/v2/appointment/public/x";
    private static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.2.2");

    /** Names of the threads that called the producer's send, as the producer's own interceptor saw them. */
    public static final Set<String> SENDING_THREADS = ConcurrentHashMap.newKeySet();

    @LocalServerPort
    private int port;

    private KafkaConsumer<String, String> consumer;
    private final Map<String, ConsumerRecord<String, String>> seen = new HashMap<>();

    @AfterAll
    static void stopKafka() {
        KAFKA.stop();
    }

    @DynamicPropertySource
    static void activity(DynamicPropertyRegistry r) {
        KAFKA.start();
        r.add("elioo.gateway.activity.enabled", () -> "true");
        r.add("elioo.gateway.activity.bootstrap-servers", KAFKA::getBootstrapServers);
    }

    @BeforeEach
    void reset() {
        resetServers();
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "it-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        consumer = new KafkaConsumer<>(props);
        consumer.subscribe(List.of(TOPIC));
    }

    @AfterEach
    void closeConsumer() {
        consumer.close(Duration.ofSeconds(2));
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    /** The record whose traceId is the one the response carried; the topic is shared by every test. */
    private ConsumerRecord<String, String> recordFor(String traceId) {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            consumer.poll(Duration.ofMillis(500)).forEach(r -> {
                if (r.value().contains("\"traceId\":\"")) {
                    seen.put(r.value().replaceAll(".*\"traceId\":\"([^\"]*)\".*", "$1"), r);
                }
            });
            if (seen.containsKey(traceId)) {
                return seen.get(traceId);
            }
        }
        throw new AssertionError("no activity record for trace " + traceId);
    }

    private static String header(ConsumerRecord<String, String> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    private static String traceId(EntityExchangeResult<byte[]> result) {
        return result.getResponseHeaders().getFirst("Trace-Id");
    }

    @Test
    void oneRecordPerRequestWithMaskedRoute() {
        EntityExchangeResult<byte[]> result = client.get().uri(uri(PATH + "?name=secret-value"))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + activeToken("u1"))
                .header(HttpHeaders.USER_AGENT, "HealthApp/2.3.1 (Android 14; Pixel 8)")
                .exchange().expectStatus().isOk().expectBody().returnResult();

        ConsumerRecord<String, String> record = recordFor(traceId(result));

        assertThat(record.key()).isEqualTo("u1");
        assertThat(record.value())
                .contains("\"userId\":\"u1\"")
                .contains("\"method\":\"GET\"")
                .contains("\"route\":\"/api/v2/appointment/patient/bookings/{id}\"")
                .contains("\"status\":200")
                .contains("\"clientIp\":\"127.0.0.1\"")
                .contains("\"appVersion\":\"HealthApp/2.3.1\"")
                .contains("\"platform\":\"Android 14\"")
                .containsPattern("\"durationMs\":\\d+")
                .contains("\"traceId\":\"" + traceId(result) + "\"")
                .doesNotContain("?")
                .doesNotContain("secret-value");
        assertThat(header(record, "ce_specversion")).isEqualTo("1.0");
        assertThat(header(record, "ce_type")).isEqualTo("gateway.activity.recorded");
        assertThat(header(record, "ce_source")).isEqualTo("/gateway");
        assertThat(UUID.fromString(header(record, "ce_id"))).isNotNull();
        assertThat(header(record, "ce_time")).isNotBlank();
        assertThat(header(record, "content-type")).isEqualTo("application/json");
    }

    @Test
    void publicRouteRecordKeyedByIp() {
        EntityExchangeResult<byte[]> result = client.get().uri(uri(PUBLIC_PATH))
                .exchange().expectStatus().isOk().expectBody().returnResult();

        ConsumerRecord<String, String> record = recordFor(traceId(result));

        assertThat(record.key()).isEqualTo("127.0.0.1");
        assertThat(record.value()).contains("\"userId\":null").contains("\"route\":\"" + PUBLIC_PATH + "\"");
    }

    @Test
    void refusedRequestsAreRecorded() {
        EntityExchangeResult<byte[]> notFound = client.get().uri(uri("/nothing/here"))
                .exchange().expectStatus().isNotFound().expectBody().returnResult();
        EntityExchangeResult<byte[]> unauthorised = client.get().uri(uri(PATH))
                .exchange().expectStatus().isUnauthorized().expectBody().returnResult();
        EntityExchangeResult<byte[]> tooLarge = client.post().uri(uri(PATH))
                .bodyValue(new byte[1024 * 1024 + 1])
                .exchange().expectStatus().isEqualTo(413).expectBody().returnResult();

        assertThat(recordFor(traceId(notFound)).value()).contains("\"status\":404");
        assertThat(recordFor(traceId(unauthorised)).value()).contains("\"status\":401");
        assertThat(recordFor(traceId(tooLarge)).value()).contains("\"status\":413").contains("\"method\":\"POST\"");
    }

    @Test
    void noKafkaCallOnAnEventLoopThread() {
        EntityExchangeResult<byte[]> result = client.get().uri(uri(PUBLIC_PATH))
                .exchange().expectStatus().isOk().expectBody().returnResult();
        recordFor(traceId(result));

        assertThat(SENDING_THREADS).isNotEmpty().containsOnly("elioo-activity-sender");
    }

    /** Remembers the thread of every send; the producer loads it from its own settings. */
    public static class ThreadRecorder implements ProducerInterceptor<String, String> {

        @Override
        public ProducerRecord<String, String> onSend(ProducerRecord<String, String> record) {
            SENDING_THREADS.add(Thread.currentThread().getName());
            return record;
        }

        @Override
        public void onAcknowledgement(RecordMetadata metadata, Exception exception) {
            // not interesting: it runs on the producer's I/O thread
        }

        @Override
        public void close() {
            // nothing to release
        }

        @Override
        public void configure(Map<String, ?> configs) {
            // nothing to configure
        }
    }
}
