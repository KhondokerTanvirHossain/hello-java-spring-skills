package {{root}}.integration.{{feature}};

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;

import {{root}}.core.messaging.ChangeType;
import {{root}}.integration.messaging.AbstractMessagingIntegrationTest;
import {{root}}.integration.security.TestJwts;
import {{root}}.{{feature}}.adapter.out.messaging.{{Feature}}ChangeAdapter;
import {{root}}.{{feature}}.application.port.out.{{Feature}}ChangePort;
import {{root}}.{{feature}}.domain.{{Feature}};

import reactor.core.publisher.Mono;

/**
 * A {{Feature}} change reaches the outbox in the use case's own transaction (GUIDE §16, accepted:
 * P50): the record and its event commit together, or neither does. The relay is off here (the test
 * base), so the rows stay as the use case wrote them.
 */
@DisplayName("{{Feature}} changes in the outbox, against real Postgres")
@Import({{Feature}}OutboxIntegrationTest.FailAfterWriting.class)
class {{Feature}}OutboxIntegrationTest extends AbstractMessagingIntegrationTest {

    private static final String URI = "/api/v1/{{service}}/{{role}}/{{resource}}";
    private static final String ROLE = "{{ROLE}}";
    private static final String IDENTITY = "user-a";
    private static final String KEY_HEADER = "Idempotency-Key";
    private static final String BODY = """
            { "type": "EXAMPLE", "value": 120 }
            """;

    @Autowired
    private FailingChangePort changePort;

    /** One outbox row, as the test reads it. */
    record OutboxRow(String topic, String key, String version, String change, String dataId) { }

    /** The real adapter, then an error when a test asks for one: the use case fails after its outbox write. */
    static final class FailingChangePort implements {{Feature}}ChangePort {

        private final {{Feature}}ChangeAdapter adapter;
        private final AtomicBoolean failNext = new AtomicBoolean();
        private final AtomicInteger written = new AtomicInteger();

        FailingChangePort({{Feature}}ChangeAdapter adapter) {
            this.adapter = adapter;
        }

        @Override
        public Mono<Void> changed({{Feature}} {{featureCamel}}, ChangeType change) {
            return adapter.changed({{featureCamel}}, change)
                    .then(Mono.fromRunnable(written::incrementAndGet))
                    .then(Mono.defer(() -> failNext.getAndSet(false)
                            ? Mono.<Void>error(new IllegalStateException("the use case fails after the outbox write (test)"))
                            : Mono.<Void>empty()));
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FailAfterWriting {

        @Bean
        @Primary
        FailingChangePort failingChangePort({{Feature}}ChangeAdapter adapter) {
            return new FailingChangePort(adapter);
        }
    }

    /**
     * FILL: insert the owning {{owner}} row the way the {{owner}} slice stores it, with the identity
     * the request carries (the lookup finds the owner by it); return its id.
     */
    private UUID given{{Owner}}(String identity) {
        UUID id = UUID.randomUUID();
        databaseClient.sql("INSERT INTO {{schema}}.{{owner_table}} (id, identity) VALUES (:id, :identity)")
                .bind("id", id)
                .bind("identity", identity)
                .then()
                .block();
        return id;
    }

    private List<OutboxRow> outbox() {
        return databaseClient.sql("""
                        SELECT topic, event_key, payload->>'version' AS version, payload->>'change' AS change,
                               payload->'data'->>'{{featureCamel}}Id' AS data_id
                        FROM {{schema}}.outbox_event ORDER BY seq
                        """)
                .map(row -> new OutboxRow(row.get("topic", String.class), row.get("event_key", String.class),
                        row.get("version", String.class), row.get("change", String.class),
                        row.get("data_id", String.class)))
                .all().collectList().block();
    }

    private Long count{{Feature}}Rows(UUID {{ownerCamel}}Id) {
        return databaseClient.sql("SELECT count(*) AS n FROM {{schema}}.{{table}} WHERE {{owner_table}}_id = :o")
                .bind("o", {{ownerCamel}}Id)
                .map(row -> row.get("n", Long.class))
                .one().block();
    }

    @Test
    @DisplayName("a create writes one CREATED event at version 1, keyed by the new id, with the record")
    void publishesChangeInSameTransaction() {
        given{{Owner}}(IDENTITY);
        AtomicReference<String> id = new AtomicReference<>();

        webTestClient.post().uri(URI)
                .headers(headers -> headers.setBearerAuth(TestJwts.token(IDENTITY, ROLE)))
                .header(KEY_HEADER, UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(BODY)
                .exchange()
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.data.id").value(value -> id.set(value.toString()));

        assertThat(outbox()).containsExactly(
                new OutboxRow("{{service}}.{{feature}}.v1", eventKey(UUID.fromString(id.get())), "1", "CREATED",
                        id.get()));
    }

    @Test
    @DisplayName("a use case that fails after its outbox write leaves neither the record nor the event")
    void nothingPublishedWhenTheUseCaseRollsBack() {
        UUID {{ownerCamel}}Id = given{{Owner}}(IDENTITY);
        int writtenBefore = changePort.written.get();
        changePort.failNext.set(true);

        webTestClient.post().uri(URI)
                .headers(headers -> headers.setBearerAuth(TestJwts.token(IDENTITY, ROLE)))
                .header(KEY_HEADER, UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(BODY)
                .exchange()
                .expectStatus().is5xxServerError();

        assertThat(changePort.written.get()).as("the adapter wrote the event before the failure").isEqualTo(writtenBefore + 1);
        assertThat(count{{Feature}}Rows({{ownerCamel}}Id)).isZero();
        assertThat(outbox()).isEmpty();
    }
}
