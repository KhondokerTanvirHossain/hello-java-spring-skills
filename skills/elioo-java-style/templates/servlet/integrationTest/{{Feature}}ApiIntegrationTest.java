package {{root}}.integration.{{feature}};

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.client.RestTestClient;

import {{root}}.integration.AbstractIntegrationTest;
import {{root}}.integration.security.TestJwts;

@DisplayName("{{Feature}} API against real Postgres")
class {{Feature}}ApiIntegrationTest extends AbstractIntegrationTest {

    private static final String URI = "/api/v1/{{service}}/{{role}}/{{resource}}";
    private static final String ROLE = "{{ROLE}}";
    private static final String IDENTITY = "user-a";
    private static final String OTHER_IDENTITY = "user-b";
    private static final String KEY_HEADER = "Idempotency-Key";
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
                .header(KEY_HEADER, UUID.randomUUID().toString())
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
                .header(KEY_HEADER, UUID.randomUUID().toString())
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
                .header(KEY_HEADER, UUID.randomUUID().toString())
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

    // A bad request answers the same code on both stacks and in both reactive styles (GUIDE §6, §8): a
    // missing body or parameter, or one that does not bind, is REQUEST_INVALID; a body that breaks its
    // constraints is FIELD_INVALID naming every such field.

    @Test
    @DisplayName("a list request without its required type is 400 REQUEST_INVALID, not 500")
    void missingTypeIs400() {
        given{{Owner}}(IDENTITY);

        restTestClient.get().uri(URI)
                .headers(headers -> headers.setBearerAuth(TestJwts.token(IDENTITY, ROLE)))
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.success").isEqualTo(false)
                .jsonPath("$.error.code").isEqualTo("REQUEST_INVALID");
    }

    @Test
    @DisplayName("a list request with a type that does not exist is 400 REQUEST_INVALID")
    void unknownTypeIs400() {
        given{{Owner}}(IDENTITY);

        restTestClient.get().uri(URI + "?type=NOT_A_TYPE")
                .headers(headers -> headers.setBearerAuth(TestJwts.token(IDENTITY, ROLE)))
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("REQUEST_INVALID");
    }

    @Test
    @DisplayName("a create without a body is 400 REQUEST_INVALID, and nothing is stored")
    void missingBodyIs400() {
        UUID ownerId = given{{Owner}}(IDENTITY);

        restTestClient.post().uri(URI)
                .headers(headers -> headers.setBearerAuth(TestJwts.token(IDENTITY, ROLE)))
                .header(KEY_HEADER, UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("REQUEST_INVALID");

        assertThat(countRows("SELECT count(*) FROM {{schema}}.{{table}} WHERE {{owner_table}}_id = :o", "o", ownerId))
                .isZero();
    }

    @Test
    @DisplayName("a body with two invalid fields is 400 FIELD_INVALID naming both, never their values")
    void invalidBodyNamesEveryField() {
        given{{Owner}}(IDENTITY);

        createWithKey(IDENTITY, UUID.randomUUID().toString(), """
                        { "value": -1 }
                        """)
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("FIELD_INVALID")
                .jsonPath("$.error.detail").value(String.class, detail -> assertThat(detail)
                        .startsWith("Invalid fields: ")
                        .contains("type")
                        .contains("value")
                        .doesNotContain("-1"));
    }

    @Test
    @DisplayName("a value with more decimals than the column keeps is 400 FIELD_INVALID, never rounded or a 409")
    void tooManyDecimalsIs400() {
        UUID ownerId = given{{Owner}}(IDENTITY);

        createWithKey(IDENTITY, UUID.randomUUID().toString(), """
                        { "type": "EXAMPLE", "value": 0.004 }
                        """)
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("FIELD_INVALID")
                .jsonPath("$.error.detail").isEqualTo("Invalid fields: value");

        assertThat(countRows("SELECT count(*) FROM {{schema}}.{{table}} WHERE {{owner_table}}_id = :o", "o", ownerId))
                .isZero();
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

    // Idempotency-Key (GUIDE §6, §9, accepted: P44). The kit's IdempotencyIntegrationTest covers the
    // rest: the same body under another path variable, a concurrent retry, the 5 s wait, rollbacks.

    /** A create as the caller, with the given key and body. */
    private RestTestClient.ResponseSpec createWithKey(String identity, String key, String body) {
        return restTestClient.post().uri(URI)
                .headers(headers -> headers.setBearerAuth(TestJwts.token(identity, ROLE)))
                .header(KEY_HEADER, key)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .exchange();
    }

    /** Asserts a 201 and returns the created id. */
    private static String createdId(RestTestClient.ResponseSpec response) {
        AtomicReference<String> id = new AtomicReference<>();
        response.expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.data.id").value(value -> id.set(value.toString()));
        return id.get();
    }

    private long countRows(String sql, String name, Object value) {
        return jdbcClient.sql(sql)
                .param(name, value)
                .query(Long.class)
                .single();
    }

    @Test
    @DisplayName("a create without Idempotency-Key is 400 FIELD_REQUIRED, and nothing is stored")
    void missingKeyIs400() {
        UUID ownerId = given{{Owner}}(IDENTITY);

        restTestClient.post().uri(URI)
                .headers(headers -> headers.setBearerAuth(TestJwts.token(IDENTITY, ROLE)))
                .contentType(MediaType.APPLICATION_JSON)
                .body(VALID_BODY)
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("FIELD_REQUIRED");

        assertThat(countRows("SELECT count(*) FROM {{schema}}.{{table}} WHERE {{owner_table}}_id = :o", "o", ownerId))
                .isZero();
    }

    @Test
    @DisplayName("a retry with the same key and body answers 201 with the same id")
    void retryReplaysSameIdAndStatus() {
        given{{Owner}}(IDENTITY);
        String key = UUID.randomUUID().toString();

        String first = createdId(createWithKey(IDENTITY, key, VALID_BODY));
        String retry = createdId(createWithKey(IDENTITY, key, VALID_BODY));

        assertThat(retry).isEqualTo(first);
    }

    @Test
    @DisplayName("a retry writes nothing: one {{table}} row and one idempotency_key row")
    void retryWritesNothing() {
        UUID ownerId = given{{Owner}}(IDENTITY);
        String key = UUID.randomUUID().toString();

        createdId(createWithKey(IDENTITY, key, VALID_BODY));
        createdId(createWithKey(IDENTITY, key, VALID_BODY));

        assertThat(countRows("SELECT count(*) FROM {{schema}}.{{table}} WHERE {{owner_table}}_id = :o", "o", ownerId))
                .isEqualTo(1L);
        assertThat(countRows("SELECT count(*) FROM {{schema}}.idempotency_key WHERE idem_key = :k", "k", key))
                .isEqualTo(1L);
    }

    @Test
    @DisplayName("the same key with another body is 422 IDEMPOTENCY_KEY_REUSED")
    void differentBodyIs422() {
        given{{Owner}}(IDENTITY);
        String key = UUID.randomUUID().toString();
        createdId(createWithKey(IDENTITY, key, VALID_BODY));

        createWithKey(IDENTITY, key, """
                        { "type": "EXAMPLE", "value": 121 }
                        """)
                .expectStatus().isEqualTo(422)
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    @DisplayName("keys are scoped per user: the same key and body from two callers create two records")
    void keysAreScopedPerUser() {
        given{{Owner}}(IDENTITY);
        given{{Owner}}(OTHER_IDENTITY);
        String key = UUID.randomUUID().toString();

        String mine = createdId(createWithKey(IDENTITY, key, VALID_BODY));
        String theirs = createdId(createWithKey(OTHER_IDENTITY, key, VALID_BODY));

        assertThat(theirs).isNotEqualTo(mine);
    }

    @Test
    @DisplayName("a retry after the record was deleted is 404 {{FEATURE}}_NOT_FOUND, like any read of it")
    void replayOfDeletedResourceIs404() {
        given{{Owner}}(IDENTITY);
        String key = UUID.randomUUID().toString();
        String id = createdId(createWithKey(IDENTITY, key, VALID_BODY));
        jdbcClient.sql("UPDATE {{schema}}.{{table}} SET deleted_at = now() WHERE id = :id")
                .param("id", UUID.fromString(id))
                .update();

        createWithKey(IDENTITY, key, VALID_BODY)
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("{{FEATURE}}_NOT_FOUND");
    }

    @Test
    @DisplayName("a refused create keeps no key: once the {{owner}} exists, the same key and body create the record")
    void retryAfterRefusalRunsAgain() {
        String key = UUID.randomUUID().toString();
        createWithKey(IDENTITY, key, VALID_BODY)
                .expectStatus().isNotFound()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("{{OWNER}}_NOT_FOUND");
        given{{Owner}}(IDENTITY);

        createdId(createWithKey(IDENTITY, key, VALID_BODY));
    }
}
