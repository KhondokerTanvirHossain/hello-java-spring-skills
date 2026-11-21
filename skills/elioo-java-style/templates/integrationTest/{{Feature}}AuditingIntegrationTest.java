package {{root}}.integration.{{feature}};

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;

import {{root}}.integration.AbstractIntegrationTest;
import {{root}}.integration.security.TestJwts;

import reactor.test.StepVerifier;

/**
 * Audit columns are filled by Spring Data auditing from the caller and the Clock, and the
 * database refuses a row without them (GUIDE §9, decided: D11). Both directions.
 */
@DisplayName("{{Feature}} audit columns against real Postgres")
class {{Feature}}AuditingIntegrationTest extends AbstractIntegrationTest {

    private static final String URI = "/api/v1/{{service}}/{{role}}/{{resource}}";
    private static final Instant NOW = Instant.parse("2026-11-21T08:00:00Z");

    @TestConfiguration
    static class FixedClock {

        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }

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
    @DisplayName("a created row carries the caller and the Clock's time in all four audit columns")
    void createStampsCallerAndClock() {
        given{{Owner}}("user-a");
        AtomicReference<String> id = new AtomicReference<>();
        webTestClient.post().uri(URI)
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a")))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""
                        { "type": "EXAMPLE", "value": 120 }
                        """)
                .exchange()
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.data.id").value(value -> id.set(value.toString()));

        StepVerifier.create(databaseClient.sql("""
                        SELECT created_by, created_at, updated_by, updated_at FROM {{schema}}.{{table}} WHERE id = :id
                        """)
                        .bind("id", UUID.fromString(id.get()))
                        .map(row -> new Object[] {
                            row.get("created_by", String.class), row.get("created_at", OffsetDateTime.class),
                            row.get("updated_by", String.class), row.get("updated_at", OffsetDateTime.class)})
                        .one())
                .assertNext(row -> {
                    assertThat(row[0]).isEqualTo("user-a");
                    assertThat(((OffsetDateTime) row[1]).toInstant()).isEqualTo(NOW);
                    assertThat(row[2]).isEqualTo("user-a");
                    assertThat(((OffsetDateTime) row[3]).toInstant()).isEqualTo(NOW);
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("a row written past auditing, without its audit columns, is refused: no default fills them")
    void insertWithoutAuditColumnsFails() {
        UUID ownerId = given{{Owner}}("user-a");

        StepVerifier.create(databaseClient.sql("""
                        INSERT INTO {{schema}}.{{table}} (id, {{owner_table}}_id, type, value)
                        VALUES (:id, :o, 'EXAMPLE', 120)
                        """)
                        .bind("id", UUID.randomUUID())
                        .bind("o", ownerId)
                        .then())
                .expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("created_by"))
                .verify();
    }
}
