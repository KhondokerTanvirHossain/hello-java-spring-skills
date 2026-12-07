package com.elioo.appointment.core.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

/** What an audit event records of an entity's change: the differing fields, never a secret (spec §5.1). */
@DisplayName("AuditDiff")
class AuditDiffTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final UUID PATIENT = UUID.fromString("77aa0000-0000-7000-8000-000000000001");

    enum Status { REQUESTED, CONFIRMED }

    record Visit(@AuditSubject UUID patientId, Status status, String room, @AuditSecret String pin) {
    }

    record Charge(BigDecimal amount, Instant at, UUID ref, Status status) {
    }

    record TwoSubjects(@AuditSubject UUID a, @AuditSubject UUID b) {
    }

    record TextSubject(@AuditSubject String name) {
    }

    record NoSubject(String name) {
    }

    private static Visit visit(Status status, String pin) {
        return new Visit(PATIENT, status, "A1", pin);
    }

    @Nested
    @DisplayName("changes")
    class Changes {

        @Test
        @DisplayName("keeps only the fields whose values differ")
        void keepsOnlyChangedFields() {
            Map<String, FieldChange> changes = AuditDiff.changes(visit(Status.REQUESTED, "1"),
                    visit(Status.CONFIRMED, "1"), MAPPER);

            assertThat(changes).containsOnlyKeys("status");
            assertThat(changes.get("status").before().asString()).isEqualTo("REQUESTED");
            assertThat(changes.get("status").after().asString()).isEqualTo("CONFIRMED");
        }

        @Test
        @DisplayName("a create records every non-secret field of the new state, before null")
        void createRecordsAllOfAfter() {
            Map<String, FieldChange> changes = AuditDiff.changes(null, visit(Status.REQUESTED, "1"), MAPPER);

            assertThat(changes).containsOnlyKeys("patientId", "status", "room");
            assertThat(changes.values()).allSatisfy(change -> assertThat(change.before().isNull()).isTrue());
            assertThat(changes.get("room").after().asString()).isEqualTo("A1");
        }

        @Test
        @DisplayName("a delete records every non-secret field of the old state, after null")
        void deleteRecordsAllOfBefore() {
            Map<String, FieldChange> changes = AuditDiff.changes(visit(Status.REQUESTED, "1"), null, MAPPER);

            assertThat(changes).containsOnlyKeys("patientId", "status", "room");
            assertThat(changes.values()).allSatisfy(change -> assertThat(change.after().isNull()).isTrue());
            assertThat(changes.get("status").before().asString()).isEqualTo("REQUESTED");
        }

        @Test
        @DisplayName("an @AuditSecret field is never recorded, changed or not")
        void secretNeverRecordedEvenWhenChanged() {
            assertThat(AuditDiff.changes(visit(Status.REQUESTED, "1"), visit(Status.REQUESTED, "2"), MAPPER))
                    .isEmpty();
            assertThat(AuditDiff.changes(visit(Status.REQUESTED, "1"), visit(Status.CONFIRMED, "2"), MAPPER))
                    .doesNotContainKey("pin");
            assertThat(AuditDiff.changes(null, visit(Status.REQUESTED, "2"), MAPPER)).doesNotContainKey("pin");
            assertThat(AuditDiff.changes(visit(Status.REQUESTED, "1"), null, MAPPER)).doesNotContainKey("pin");
        }

        @Test
        @DisplayName("fields come in the record's component order")
        void componentOrder() {
            Map<String, FieldChange> changes = AuditDiff.changes(null, visit(Status.REQUESTED, "1"), MAPPER);

            assertThat(changes.keySet()).containsExactly("patientId", "status", "room");
        }

        @Test
        @DisplayName("values become JSON as the mapper writes them")
        void valuesAsJson() {
            Instant at = Instant.parse("2026-12-04T09:12:44.120Z");
            UUID ref = UUID.fromString("3f9c0000-0000-7000-8000-000000000002");
            Charge after = new Charge(new BigDecimal("5.50"), at, ref, Status.CONFIRMED);

            Map<String, FieldChange> changes = AuditDiff.changes(null, after, MAPPER);

            assertThat(changes.get("amount").after()).isEqualTo(MAPPER.valueToTree(new BigDecimal("5.50")));
            assertThat(changes.get("at").after().asString()).isEqualTo("2026-12-04T09:12:44.120Z");
            assertThat(changes.get("ref").after().asString()).isEqualTo(ref.toString());
            assertThat(changes.get("status").after().asString()).isEqualTo("CONFIRMED");
        }

        @Test
        @DisplayName("both states null is refused")
        void bothNullRefused() {
            assertThatThrownBy(() -> AuditDiff.changes(null, null, MAPPER))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("two different record types are refused")
        void differentRecordTypesRefused() {
            assertThatThrownBy(() -> AuditDiff.changes(visit(Status.REQUESTED, "1"), new NoSubject("x"), MAPPER))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("subjectOf")
    class Subject {

        @Test
        @DisplayName("is the value of the @AuditSubject component")
        void subjectFromAnnotatedComponent() {
            assertThat(AuditDiff.subjectOf(visit(Status.REQUESTED, "1"))).isEqualTo(PATIENT);
        }

        @Test
        @DisplayName("is null when no component names one")
        void noSubjectIsNull() {
            assertThat(AuditDiff.subjectOf(new NoSubject("x"))).isNull();
        }

        @Test
        @DisplayName("two subjects are refused, naming the record class and no value")
        void twoSubjectsRefused() {
            assertThatThrownBy(() -> AuditDiff.subjectOf(new TwoSubjects(PATIENT, PATIENT)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("TwoSubjects")
                    .hasMessageNotContaining(PATIENT.toString());
        }

        @Test
        @DisplayName("a subject on a non-UUID component is refused, naming the record class and no value")
        void subjectOnStringRefused() {
            assertThatThrownBy(() -> AuditDiff.subjectOf(new TextSubject("Jane Roe")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("TextSubject")
                    .hasMessageNotContaining("Jane Roe");
        }
    }
}
