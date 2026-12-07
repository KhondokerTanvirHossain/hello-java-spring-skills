package {{root}}.integration.{{feature}};

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;

import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;
import {{root}}.integration.AbstractIntegrationTest;
import {{root}}.integration.security.TestJwts;
import {{root}}.{{feature}}.adapter.out.persistence.repository.{{Feature}}JdbcRepository;

/**
 * Audit columns are filled by Spring Data auditing from the caller and the Clock, and the
 * database refuses a row without them (GUIDE §9, decided: D11). Both directions.
 */
@DisplayName("{{Feature}} audit columns against real Postgres")
class {{Feature}}AuditingIntegrationTest extends AbstractIntegrationTest {

    private static final String URI = "/api/v1/{{service}}/{{role}}/{{resource}}";
    private static final String ROLE = "{{ROLE}}";
    private static final Instant NOW = Instant.parse("2026-11-21T08:00:00Z");

    private static final Instant LATER = Instant.parse("2026-11-21T09:30:00Z");
    private static final AtomicReference<Instant> CLOCK_NOW = new AtomicReference<>(NOW);

    /** A clock the test moves forward, so "updated" can be told apart from "created". */
    @TestConfiguration
    static class TestClock {

        @Bean
        @Primary
        Clock movableClock() {
            return new Clock() {
                @Override
                public ZoneId getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(ZoneId zone) {
                    return this;
                }

                @Override
                public Instant instant() {
                    return CLOCK_NOW.get();
                }
            };
        }
    }

    @Autowired
    private {{Feature}}JdbcRepository repository;

    @BeforeEach
    void startTheClock() {
        CLOCK_NOW.set(NOW);
    }

    private UUID createAs(String identity) {
        AtomicReference<String> id = new AtomicReference<>();
        restTestClient.post().uri(URI)
                .headers(headers -> headers.setBearerAuth(TestJwts.token(identity, ROLE)))
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .body("""
                        { "type": "EXAMPLE", "value": 120 }
                        """)
                .exchange()
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.data.id").value(value -> id.set(value.toString()));
        return UUID.fromString(id.get());
    }

    private UUID given{{Owner}}(String identity) {
        UUID id = UUID.randomUUID();
        jdbcClient.sql("INSERT INTO {{schema}}.{{owner_table}} (id, identity) VALUES (:id, :identity)")
                .param("id", id)
                .param("identity", identity)
                .update();
        return id;
    }

    /** The row's created_by, created_at, updated_by and updated_at. */
    private Object[] auditColumns(UUID id) {
        return jdbcClient.sql("""
                        SELECT created_by, created_at, updated_by, updated_at FROM {{schema}}.{{table}} WHERE id = :id
                        """)
                .param("id", id)
                .query((row, rowNum) -> new Object[] {
                    row.getString("created_by"), row.getObject("created_at", OffsetDateTime.class),
                    row.getString("updated_by"), row.getObject("updated_at", OffsetDateTime.class)})
                .single();
    }

    @Test
    @DisplayName("a created row carries the caller and the Clock's time in all four audit columns")
    void createStampsCallerAndClock() {
        given{{Owner}}("user-a");
        UUID id = createAs("user-a");

        Object[] row = auditColumns(id);

        assertThat(row[0]).isEqualTo("user-a");
        assertThat(((OffsetDateTime) row[1]).toInstant()).isEqualTo(NOW);
        assertThat(row[2]).isEqualTo("user-a");
        assertThat(((OffsetDateTime) row[3]).toInstant()).isEqualTo(NOW);
    }

    @Test
    @DisplayName("a row written past auditing, without its audit columns, is refused: no default fills them")
    void insertWithoutAuditColumnsFails() {
        UUID ownerId = given{{Owner}}("user-a");

        assertThatThrownBy(() -> jdbcClient.sql("""
                        INSERT INTO {{schema}}.{{table}} (id, {{owner_table}}_id, type, value)
                        VALUES (:id, :o, 'EXAMPLE', 120)
                        """)
                        .param("id", UUID.randomUUID())
                        .param("o", ownerId)
                        .update())
                .hasMessageContaining("created_by");
    }

    @Test
    @DisplayName("updateOwned(id, owner, fields) stamps updated_at and updated_by, and keeps created_at")
    void updateStampsTimeAndActor() {
        UUID ownerId = given{{Owner}}("user-a");
        UUID id = createAs("user-a");
        CLOCK_NOW.set(LATER);

        assertThat(repository.updateOwned(id, ownerId, Map.of("value", new BigDecimal("130")))).isNotNull();

        Object[] row = auditColumns(id);
        assertThat(((OffsetDateTime) row[1]).toInstant()).as("created_at").isEqualTo(NOW);
        assertThat(((OffsetDateTime) row[3]).toInstant()).as("updated_at").isEqualTo(LATER);
        assertThat(row[2]).as("updated_by: no caller here, so the auditor's system").isEqualTo("system");
    }

    @Test
    @DisplayName("updateOwned(id, owner, fields) refuses an audit column as a field")
    void updateRefusesAuditColumns() {
        UUID ownerId = given{{Owner}}("user-a");
        UUID id = createAs("user-a");

        assertThatThrownBy(() -> repository.updateOwned(id, ownerId, Map.of("createdBy", "someone-else")))
                .isInstanceOf(AppException.class)
                .satisfies(e -> assertThat(((AppException) e).getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID));
    }
}
