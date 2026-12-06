package com.elioo.audit.console;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("AuditSearch")
class AuditSearchTest {

    private static final Instant NOW = Instant.parse("2026-12-06T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    @DisplayName("with no range the last 30 days are searched, from page 0")
    void defaultsToTheLast30Days() {
        AuditSearch search = AuditSearch.of(Map.of(), CLOCK);

        assertThat(search.from()).isEqualTo(Instant.parse("2026-11-06T10:00:00Z"));
        assertThat(search.to()).isNull();
        assertThat(search.page()).isZero();
        assertThat(search.asQuery()).containsOnlyKeys("from");
    }

    @Test
    @DisplayName("blank values are no filter; the rest is read and echoed in the query")
    void readsFilters() {
        UUID subject = UUID.randomUUID();
        UUID entity = UUID.randomUUID();
        Map<String, String> params = new HashMap<>();
        params.put("subjectId", subject.toString());
        params.put("entityType", "Booking");
        params.put("entityId", entity.toString());
        params.put("actor", " ");
        params.put("traceId", "abc123");
        params.put("from", "2026-12-01");
        params.put("to", "2026-12-02");
        params.put("page", "2");

        AuditSearch search = AuditSearch.of(params, CLOCK);

        assertThat(search.subjectId()).isEqualTo(subject);
        assertThat(search.entityType()).isEqualTo("Booking");
        assertThat(search.entityId()).isEqualTo(entity);
        assertThat(search.actor()).isNull();
        assertThat(search.traceId()).isEqualTo("abc123");
        assertThat(search.from()).isEqualTo(Instant.parse("2026-12-01T00:00:00Z"));
        assertThat(search.to()).isEqualTo(Instant.parse("2026-12-03T00:00:00Z"));
        assertThat(search.page()).isEqualTo(2);
        assertThat(search.asQuery()).containsEntry("subjectId", subject.toString()).containsEntry("page", "2")
                .doesNotContainKey("actor");
    }

    @Test
    @DisplayName("a bad value is refused by field name, never quoting the value")
    void refusesBadValues() {
        assertThatThrownBy(() -> AuditSearch.of(Map.of("subjectId", "secret-not-a-uuid", "page", "-1"), CLOCK))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid fields: subjectId, page");
        assertThatThrownBy(() -> AuditSearch.of(Map.of("from", "2026-12-05", "to", "2026-12-01"), CLOCK))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid fields: from, to");
        assertThatThrownBy(() -> AuditSearch.of(Map.of("entityType", "a b;drop"), CLOCK))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid fields: entityType");
    }
}
