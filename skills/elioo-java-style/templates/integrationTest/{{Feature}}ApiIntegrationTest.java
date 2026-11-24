package {{root}}.integration.{{feature}};

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import {{root}}.integration.AbstractIntegrationTest;
import {{root}}.integration.security.TestJwts;

import reactor.test.StepVerifier;

@DisplayName("{{Feature}} API against real Postgres")
class {{Feature}}ApiIntegrationTest extends AbstractIntegrationTest {

    private static final String URI = "/api/v1/{{service}}/{{role}}/{{resource}}";
    private static final String ROLE = "{{ROLE}}";
    private static final String IDENTITY = "user-a";
    private static final String OTHER_IDENTITY = "user-b";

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

    @Test
    @DisplayName("stores the record and answers 201 with the envelope")
    void createsRecord() {
        UUID ownerId = given{{Owner}}(IDENTITY);

        webTestClient.post().uri(URI)
                .headers(headers -> headers.setBearerAuth(TestJwts.token(IDENTITY, ROLE)))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        { "type": "EXAMPLE", "value": 120 }
                        """)
                .exchange()
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.success").isEqualTo(true)
                .jsonPath("$.data.{{ownerCamel}}Id").isEqualTo(ownerId.toString());

        StepVerifier.create(databaseClient.sql("""
                        SELECT count(*) AS n FROM {{schema}}.{{table}}
                        WHERE {{owner_table}}_id = :o AND deleted_at IS NULL
                        """)
                        .bind("o", ownerId)
                        .map(row -> row.get("n", Long.class))
                        .one())
                .expectNext(1L)
                .verifyComplete();
    }

    @Test
    @DisplayName("answers 404 with code {{OWNER}}_NOT_FOUND for an unknown identity")
    void unknownIdentity() {
        webTestClient.post().uri(URI)
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-unknown", ROLE)))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        { "type": "EXAMPLE", "value": 120 }
                        """)
                .exchange()
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("{{OWNER}}_NOT_FOUND");
    }

    @Test
    @DisplayName("the CHECK constraint refuses a non-positive value, even past the service")
    void databaseRefusesInvalidValue() {
        UUID ownerId = given{{Owner}}(IDENTITY);

        StepVerifier.create(databaseClient.sql("""
                        INSERT INTO {{schema}}.{{table}}
                            (id, {{owner_table}}_id, type, value, created_by, created_at, updated_by, updated_at)
                        VALUES (:id, :o, 'EXAMPLE', 0, 'test', now(), 'test', now())
                        """)
                        .bind("id", UUID.randomUUID())
                        .bind("o", ownerId)
                        .then())
                .expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("{{table}}_value_chk"))
                .verify();
    }

    /** Creates a record as the given caller through the API; returns its id. */
    private String createRecordAs(String identity) {
        AtomicReference<String> id = new AtomicReference<>();
        webTestClient.post().uri(URI)
                .headers(headers -> headers.setBearerAuth(TestJwts.token(identity, ROLE)))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        { "type": "EXAMPLE", "value": 120 }
                        """)
                .exchange()
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.data.id").value(value -> id.set(value.toString()));
        return id.get();
    }

    @Test
    @DisplayName("the owner reads their own record by id")
    void ownerReadsOwnRecord() {
        given{{Owner}}(IDENTITY);
        String id = createRecordAs(IDENTITY);

        webTestClient.get().uri(URI + "/" + id)
                .headers(headers -> headers.setBearerAuth(TestJwts.token(IDENTITY, ROLE)))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.data.id").isEqualTo(id);
    }

    @Test
    @DisplayName("another caller gets 404, not 403, for the same id: the record's existence is not revealed")
    void otherCallerGets404ForTheSameId() {
        given{{Owner}}(IDENTITY);
        given{{Owner}}(OTHER_IDENTITY);
        String id = createRecordAs(IDENTITY);

        webTestClient.get().uri(URI + "/" + id)
                .headers(headers -> headers.setBearerAuth(TestJwts.token(OTHER_IDENTITY, ROLE)))
                .exchange()
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("{{FEATURE}}_NOT_FOUND");
    }

    @Test
    @DisplayName("a malformed id is 400 REQUEST_INVALID, not 500")
    void malformedIdIs400() {
        given{{Owner}}(IDENTITY);

        webTestClient.get().uri(URI + "/not-a-uuid")
                .headers(headers -> headers.setBearerAuth(TestJwts.token(IDENTITY, ROLE)))
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("REQUEST_INVALID");
    }

    @Test
    @DisplayName("a request without a token is 401, before any handler runs")
    void noTokenIs401() {
        webTestClient.get().uri(URI + "?type=EXAMPLE")
                .exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("a token for another role is 403, before any handler runs (accepted: P20)")
    void otherRoleIs403() {
        given{{Owner}}(IDENTITY);

        webTestClient.get().uri(URI + "?type=EXAMPLE")
                .headers(headers -> headers.setBearerAuth(TestJwts.token(IDENTITY, "NOT_" + ROLE)))
                .exchange()
                .expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("AUTH_FORBIDDEN");
    }

    @Test
    @DisplayName("a list request without its required type is 400, not 500")
    void missingTypeIs400() {
        given{{Owner}}(IDENTITY);

        webTestClient.get().uri(URI)
                .headers(headers -> headers.setBearerAuth(TestJwts.token(IDENTITY, ROLE)))
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.success").isEqualTo(false);
    }
}
