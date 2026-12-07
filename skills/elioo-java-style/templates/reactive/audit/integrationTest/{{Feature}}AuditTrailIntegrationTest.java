package {{root}}.integration.{{feature}};

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import {{root}}.integration.messaging.AbstractMessagingIntegrationTest;
import {{root}}.integration.security.TestJwts;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A {{Feature}}'s audit trail reaches the outbox in the use case's own transaction (GUIDE §17,
 * accepted: P46): the record and its audit event commit together, or neither does; a sensitive read is
 * recorded once it succeeded and never when it failed. The relay is off here (the test base), so the
 * rows stay as the use case wrote them, on the service's audit topic.
 */
@DisplayName("{{Feature}} audit trail in the outbox, against real Postgres")
class {{Feature}}AuditTrailIntegrationTest extends AbstractMessagingIntegrationTest {

    private static final String URI = "/api/v1/{{service}}/{{role}}/{{resource}}";
    private static final String ROLE = "{{ROLE}}";
    private static final String IDENTITY = "user-a";
    private static final String OTHER_IDENTITY = "user-b";
    private static final String KEY_HEADER = "Idempotency-Key";
    private static final String AUDIT_TOPIC = "{{service}}.audit.v1";
    private static final String BODY = """
            { "type": "EXAMPLE", "value": 120 }
            """;
    private static final String INVALID_BODY = """
            { "type": "EXAMPLE", "value": 0 }
            """;

    @Autowired
    private JsonMapper mapper;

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

    /** The audit events in the outbox, oldest first: each row's payload is the event the audit service reads. */
    private List<JsonNode> auditEvents() {
        return databaseClient.sql("SELECT payload::text AS payload FROM {{schema}}.outbox_event WHERE topic = :topic ORDER BY seq")
                .bind("topic", AUDIT_TOPIC)
                .map(row -> mapper.readTree(row.get("payload", String.class)))
                .all().collectList().block();
    }

    /** Creates a record as the given caller through the API; returns its id. */
    private String createRecordAs(String identity) {
        AtomicReference<String> id = new AtomicReference<>();
        webTestClient.post().uri(URI)
                .headers(headers -> headers.setBearerAuth(TestJwts.token(identity, ROLE)))
                .header(KEY_HEADER, UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(BODY)
                .exchange()
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.data.id").value(value -> id.set(value.toString()));
        return id.get();
    }

    @Test
    @DisplayName("a create writes one CREATED event with the record's fields, in its transaction; a refused create writes none")
    void auditsChangeInSameTransaction() {
        UUID {{ownerCamel}}Id = given{{Owner}}(IDENTITY);

        String id = createRecordAs(IDENTITY);

        assertThat(auditEvents()).singleElement().satisfies(event -> {
            assertThat(event.path("action").asString()).isEqualTo("CREATED");
            assertThat(event.path("entityType").asString()).isEqualTo("{{table-kebab}}");
            assertThat(event.path("entityId").asString()).isEqualTo(id);
            assertThat(event.path("subjectId").asString()).isEqualTo({{ownerCamel}}Id.toString());
            assertThat(event.path("actor").asString()).isEqualTo(IDENTITY);
            assertThat(event.path("changes").propertyNames())
                    .containsExactlyInAnyOrder("id", "{{ownerCamel}}Id", "type", "value");
        });

        webTestClient.post().uri(URI)
                .headers(headers -> headers.setBearerAuth(TestJwts.token(IDENTITY, ROLE)))
                .header(KEY_HEADER, UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(INVALID_BODY)
                .exchange()
                .expectStatus().isBadRequest();

        assertThat(auditEvents()).as("the refused create left no event").hasSize(1);
    }

    @Test
    @DisplayName("a read by id writes one VIEWED event with its purpose and the caller")
    void auditsSensitiveRead() {
        given{{Owner}}(IDENTITY);
        String id = createRecordAs(IDENTITY);

        webTestClient.get().uri(URI + "/" + id)
                .headers(headers -> headers.setBearerAuth(TestJwts.token(IDENTITY, ROLE)))
                .exchange()
                .expectStatus().isOk();

        assertThat(auditEvents()).hasSize(2).last().satisfies(event -> {
            assertThat(event.path("action").asString()).isEqualTo("VIEWED");
            assertThat(event.path("purpose").asString()).isEqualTo("VIEW_RECORD");
            assertThat(event.path("actor").asString()).isEqualTo(IDENTITY);
            assertThat(event.path("entityId").asString()).isEqualTo(id);
        });
    }

    @Test
    @DisplayName("a read of another owner's record is 404 and writes no event")
    void doesNotAuditFailedRead() {
        given{{Owner}}(IDENTITY);
        given{{Owner}}(OTHER_IDENTITY);
        String id = createRecordAs(IDENTITY);
        int before = auditEvents().size();

        webTestClient.get().uri(URI + "/" + id)
                .headers(headers -> headers.setBearerAuth(TestJwts.token(OTHER_IDENTITY, ROLE)))
                .exchange()
                .expectStatus().isNotFound();

        assertThat(auditEvents()).hasSize(before);
    }
}
