package {{root}}.integration.{{feature}};

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import {{root}}.core.filters.HeaderNames;
import {{root}}.integration.AbstractIntegrationTest;

import reactor.test.StepVerifier;

@DisplayName("{{Feature}} API against real Postgres")
class {{Feature}}ApiIntegrationTest extends AbstractIntegrationTest {

    private static final String URI = "/api/v1/{{service}}/{{role}}/{{resource}}";
    private static final String IDENTITY = "AB123456789";

    /**
     * FILL: insert the owning {{owner}} row the way the {{owner}} slice stores it, with the identity
     * the request carries (the lookup finds the owner by it); return its id.
     */
    private String given{{Owner}}(String identity) {
        String id = UUID.randomUUID().toString();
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
        String ownerId = given{{Owner}}(IDENTITY);

        webTestClient.post().uri(URI)
                .header(HeaderNames.IDENTITY, IDENTITY)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        { "type": "EXAMPLE", "value": 120 }
                        """)
                .exchange()
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.success").isEqualTo(true)
                .jsonPath("$.data.{{ownerCamel}}Id").isEqualTo(ownerId);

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
                .header(HeaderNames.IDENTITY, "ZZ000000000")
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
        String ownerId = given{{Owner}}(IDENTITY);

        StepVerifier.create(databaseClient.sql("""
                        INSERT INTO {{schema}}.{{table}} (id, {{owner_table}}_id, type, value)
                        VALUES ('x', :o, 'EXAMPLE', 0)
                        """)
                        .bind("o", ownerId)
                        .then())
                .expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("{{table}}_value_chk"))
                .verify();
    }
}
