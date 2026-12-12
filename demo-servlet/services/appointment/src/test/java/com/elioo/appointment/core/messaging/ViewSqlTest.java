package com.elioo.appointment.core.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The consumer's writes to a {@code *_view} table (spec §5.4): every one conditional on the version. */
@DisplayName("ViewSql")
class ViewSqlTest {

    private static final List<String> COLUMNS = List.of("a", "b");

    @Test
    @DisplayName("upsert: insert, or update only when the event's version is newer")
    void upsertIsTheConditionalUpsert() {
        assertThat(ViewSql.upsert("s.v", COLUMNS)).isEqualTo(
                "INSERT INTO s.v AS v (id, a, b, source_version, deleted) VALUES (:id, :a, :b, :source_version, false)\n"
                + "ON CONFLICT (id) DO UPDATE SET a = EXCLUDED.a, b = EXCLUDED.b, source_version = EXCLUDED.source_version, deleted = false\n"
                + "WHERE v.source_version < EXCLUDED.source_version");
    }

    @Test
    @DisplayName("markDeleted: clears the data columns, keeps the version, and leaves a marker for an unknown id")
    void markDeletedClearsDataKeepsVersion() {
        assertThat(ViewSql.markDeleted("s.v", COLUMNS)).isEqualTo(
                "INSERT INTO s.v AS v (id, source_version, deleted) VALUES (:id, :source_version, true)\n"
                + "ON CONFLICT (id) DO UPDATE SET a = NULL, b = NULL, source_version = EXCLUDED.source_version, deleted = true\n"
                + "WHERE v.source_version < EXCLUDED.source_version");
    }

    @Test
    @DisplayName("removeTombstoned: deletes the row only when it is marked deleted")
    void removeTombstonedOnlyDeleted() {
        assertThat(ViewSql.removeTombstoned("s.v")).isEqualTo("DELETE FROM s.v WHERE id = :id AND deleted = true");
    }

    @Test
    @DisplayName("an unqualified table is a tenant's under tenancy, found through the transaction's search_path (P51)")
    void unqualifiedTableIsTheTenants() {
        assertThat(ViewSql.removeTombstoned("v")).isEqualTo("DELETE FROM v WHERE id = :id AND deleted = true");
        assertThat(ViewSql.upsert("v", COLUMNS)).startsWith("INSERT INTO v AS v (id, a, b, source_version, deleted)");
    }

    @Test
    @DisplayName("a table or column with quotes, spaces or capitals, an empty part or a reserved column is refused")
    void refusesAnIdentifierWithQuotesOrSpaces() {
        assertThatThrownBy(() -> ViewSql.upsert("s.v; DROP TABLE s.v", COLUMNS)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ViewSql.upsert("\"s\".v", COLUMNS)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ViewSql.removeTombstoned("s.")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ViewSql.removeTombstoned(".v")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ViewSql.removeTombstoned("a.b.v")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ViewSql.upsert("s.v", List.of("a b"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ViewSql.markDeleted("s.v", List.of("a\""))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ViewSql.upsert("s.v", List.of("Given_name"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ViewSql.upsert("s.v", List.of("source_version"))).isInstanceOf(IllegalArgumentException.class);
    }
}
