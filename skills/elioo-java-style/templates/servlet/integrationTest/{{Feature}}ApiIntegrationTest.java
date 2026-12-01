package {{root}}.integration.{{feature}};

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import {{root}}.integration.AbstractIntegrationTest;
import {{root}}.integration.security.TestJwts;

@DisplayName("{{Feature}} API against real Postgres")
class {{Feature}}ApiIntegrationTest extends AbstractIntegrationTest {

    private static final String URI = "/api/v1/{{service}}/{{role}}/{{resource}}";
    private static final String ROLE = "{{ROLE}}";
    private static final String IDENTITY = "user-a";
    private static final String OTHER_IDENTITY = "user-b";
    private static final String VALID_BODY = """
            { "type": "EXAMPLE", "value": 120 }
            """;

    /**
     * FILL: insert the owning {{owner}} row the way the {{owner}} slice stores it, with the identity
     * the request carries (the lookup finds the owner by it); return its id.
     */
    private UUID given{{Owner}}(String identity) {
        UUID id = UUID.randomUUID();
        jdbcClient.sql("INSERT INTO {{schema}}.{{owner_table}} (id, identity) VALUES (:id, :identity)")
                .param("id", id)
                .param("identity", identity)
                .update();
        return id;
    }

    @Test
    @DisplayName("stores the record and answers 201 with the envelope")
    void createsRecord() {
        UUID ownerId = given{{Owner}}(IDENTITY);

        restTestClient.post().uri(URI)
                .headers(headers -> headers.setBearerAuth(TestJwts.token(IDENTITY, ROLE)))
                .contentType(MediaType.APPLICATION_JSON)
                .body(VALID_BODY)
                .exchange()
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.success").isEqualTo(true)
                .jsonPath("$.data.{{ownerCamel}}Id").isEqualTo(ownerId.toString());

        Long rows = jdbcClient.sql("""
                        SELECT count(*) FROM {{schema}}.{{table}}
                        WHERE {{owner_table}}_id = :o AND deleted_at IS NULL
                        """)
                .param("o", ownerId)
                .query(Long.class)
                .single();
        assertThat(rows).isEqualTo(1L);
    }

    @Test
    @DisplayName("answers 404 with code {{OWNER}}_NOT_FOUND for an unknown identity")
    void unknownIdentity() {
        restTestClient.post().uri(URI)
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-unknown", ROLE)))
                .contentType(MediaType.APPLICATION_JSON)
                .body(VALID_BODY)
                .exchange()
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("{{OWNER}}_NOT_FOUND");
    }

    @Test
    @DisplayName("the CHECK constraint refuses a non-positive value, even past the service")
    void databaseRefusesInvalidValue() {
        UUID ownerId = given{{Owner}}(IDENTITY);

        assertThatThrownBy(() -> jdbcClient.sql("""
                        INSERT INTO {{schema}}.{{table}}
                            (id, {{owner_table}}_id, type, value, created_by, created_at, updated_by, updated_at)
                        VALUES (:id, :o, 'EXAMPLE', 0, 'test', now(), 'test', now())
                        """)
                        .param("id", UUID.randomUUID())
                        .param("o", ownerId)
                        .update())
                .hasMessageContaining("{{table}}_value_chk");
    }

    /** Creates a record as the given caller through the API; returns its id. */
    private String createRecordAs(String identity) {
        AtomicReference<String> id = new AtomicReference<>();
        restTestClient.post().uri(URI)
                .headers(headers -> headers.setBearerAuth(TestJwts.token(identity, ROLE)))
                .contentType(MediaType.APPLICATION_JSON)
                .body(VALID_BODY)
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

        restTestClient.get().uri(URI + "/" + id)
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

        restTestClient.get().uri(URI + "/" + id)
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

        restTestClient.get().uri(URI + "/not-a-uuid")
                .headers(headers -> headers.setBearerAuth(TestJwts.token(IDENTITY, ROLE)))
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("REQUEST_INVALID");
    }

    @Test
    @DisplayName("a request without a token is 401, before any handler runs")
    void noTokenIs401() {
        restTestClient.get().uri(URI + "?type=EXAMPLE")
                .exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("a token for another role is 403, before any handler runs (accepted: P20)")
    void otherRoleIs403() {
        given{{Owner}}(IDENTITY);

        restTestClient.get().uri(URI + "?type=EXAMPLE")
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

        restTestClient.get().uri(URI)
                .headers(headers -> headers.setBearerAuth(TestJwts.token(IDENTITY, ROLE)))
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.success").isEqualTo(false);
    }

    @Test
    @DisplayName("a list answers the caller's own records only, one page, with meta.pagination counting all of them")
    void listsOwnRecordsByPage() {
        given{{Owner}}(IDENTITY);
        given{{Owner}}(OTHER_IDENTITY);
        createRecordAs(IDENTITY);
        createRecordAs(IDENTITY);
        createRecordAs(IDENTITY);
        createRecordAs(OTHER_IDENTITY);

        restTestClient.get().uri(URI + "?type=EXAMPLE&page=0&size=2")
                .headers(headers -> headers.setBearerAuth(TestJwts.token(IDENTITY, ROLE)))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.data.length()").isEqualTo(2)
                .jsonPath("$.meta.pagination.totalElements").isEqualTo(3)
                .jsonPath("$.meta.pagination.totalPages").isEqualTo(2);
    }

    @Test
    @DisplayName("a stored row the code cannot read back (a type it no longer knows) is 500 DATABASE_ERROR, not INTERNAL_ERROR")
    void unreadableRowIsDatabaseError() {
        UUID ownerId = given{{Owner}}(IDENTITY);
        UUID id = UUID.randomUUID();
        jdbcClient.sql("""
                        INSERT INTO {{schema}}.{{table}}
                            (id, {{owner_table}}_id, type, value, created_by, created_at, updated_by, updated_at)
                        VALUES (:id, :o, 'NOT_A_TYPE', 120, 'test', now(), 'test', now())
                        """)
                .param("id", id)
                .param("o", ownerId)
                .update();

        restTestClient.get().uri(URI + "/" + id)
                .headers(headers -> headers.setBearerAuth(TestJwts.token(IDENTITY, ROLE)))
                .exchange()
                .expectStatus().isEqualTo(500)
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("DATABASE_ERROR");
    }

    @Test
    @DisplayName("a sort by a property the record does not have is 400 FIELD_INVALID in the envelope, never SQL built from it")
    void unknownSortIs400() {
        given{{Owner}}(IDENTITY);

        restTestClient.get().uri(URI + "?type=EXAMPLE&sort=nope,asc")
                .headers(headers -> headers.setBearerAuth(TestJwts.token(IDENTITY, ROLE)))
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.success").isEqualTo(false)
                .jsonPath("$.error.code").isEqualTo("FIELD_INVALID");
    }
}
