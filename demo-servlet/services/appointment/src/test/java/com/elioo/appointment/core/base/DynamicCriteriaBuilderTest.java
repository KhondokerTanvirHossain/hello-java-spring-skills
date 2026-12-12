package com.elioo.appointment.core.base;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.jdbc.core.JdbcAggregateTemplate;
import org.springframework.data.jdbc.core.convert.JdbcConverter;
import org.springframework.data.jdbc.core.mapping.JdbcMappingContext;
import org.springframework.data.relational.core.query.Criteria;

import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

@DisplayName("DynamicCriteriaBuilder")
class DynamicCriteriaBuilderTest {

    @Test
    @DisplayName("a filter key the endpoint does not allow is FIELD_INVALID, before any mapping is read (accepted: P21)")
    void unlistedKeyIsRefused() {
        assertThatThrownBy(() -> DynamicCriteriaBuilder.buildSingleValueCriteria(
                null, Object.class, Map.of("patientId", "00000000-0000-7000-8000-000000000001"), Set.of("type")))
                .isInstanceOfSatisfying(AppException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID));
        assertThatThrownBy(() -> DynamicCriteriaBuilder.buildListValueCriteria(
                null, Object.class, Map.of("patientId", List.of("x")), Set.of("type")))
                .isInstanceOf(AppException.class);
    }

    /** An entity as Spring Data JDBC maps it: a persistent property, a transient one. */
    static class Reading {

        @Id
        private Long id;

        private Integer level;

        private Instant measuredAt;

        private Boolean active;

        private UUID patientId;

        private LocalDate measuredOn;

        @Transient
        private String note;
    }

    @Nested
    @DisplayName("allowed keys, checked against the JDBC mapping")
    class Mapped {

        private final JdbcAggregateTemplate template = templateOver(new JdbcMappingContext());

        private static JdbcAggregateTemplate templateOver(JdbcMappingContext context) {
            JdbcAggregateTemplate template = mock(JdbcAggregateTemplate.class);
            JdbcConverter converter = mock(JdbcConverter.class);
            when(template.getConverter()).thenReturn(converter);
            when(converter.getMappingContext()).thenReturn(context);
            return template;
        }

        @Test
        @DisplayName("an allowed key the entity does not map, or maps as transient, is FIELD_INVALID")
        void unmappedKeyIsRefused() {
            assertThatThrownBy(() -> DynamicCriteriaBuilder.buildSingleValueCriteria(
                    template, Reading.class, Map.of("nope", "1"), Set.of("nope")))
                    .isInstanceOfSatisfying(AppException.class, e -> {
                        assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID);
                        assertThat(e.getDetails()).isEqualTo("nope");
                    });
            assertThatThrownBy(() -> DynamicCriteriaBuilder.buildSingleValueCriteria(
                    template, Reading.class, Map.of("note", "x"), Set.of("note")))
                    .isInstanceOf(AppException.class);
        }

        @Test
        @DisplayName("a value is converted to the property's type, never left as text")
        void valueIsConverted() {
            Criteria single = DynamicCriteriaBuilder.buildSingleValueCriteria(
                    template, Reading.class, Map.of("measuredAt", "2026-11-21T08:00:00Z"), Set.of("measuredAt"));
            Criteria list = DynamicCriteriaBuilder.buildListValueCriteria(
                    template, Reading.class, Map.of("level", List.of("1", "2")), Set.of("level"));

            assertThat(single.getValue()).isEqualTo(Instant.parse("2026-11-21T08:00:00Z"));
            assertThat(list.getValue()).isEqualTo(List.of(1, 2));
        }

        @Test
        @DisplayName("a value the property's type cannot take is FIELD_INVALID naming the property")
        void unconvertibleValueIsRefused() {
            assertThatThrownBy(() -> DynamicCriteriaBuilder.buildSingleValueCriteria(
                    template, Reading.class, Map.of("level", "high"), Set.of("level")))
                    .isInstanceOfSatisfying(AppException.class, e -> {
                        assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID);
                        assertThat(e.getDetails()).isEqualTo("level");
                    });
        }

        @Test
        @DisplayName("a UUID and a LocalDate property take their own types, never a refusal")
        void uuidAndLocalDateAreConverted() {
            Criteria patient = DynamicCriteriaBuilder.buildSingleValueCriteria(template, Reading.class,
                    Map.of("patientId", "0190a000-0000-7000-8000-000000000001"), Set.of("patientId"));
            Criteria days = DynamicCriteriaBuilder.buildListValueCriteria(template, Reading.class,
                    Map.of("measuredOn", List.of("2026-11-21", "2026-11-22")), Set.of("measuredOn"));

            assertThat(patient.getValue()).isEqualTo(UUID.fromString("0190a000-0000-7000-8000-000000000001"));
            assertThat(days.getValue()).isEqualTo(List.of(LocalDate.of(2026, 11, 21), LocalDate.of(2026, 11, 22)));
        }

        @Test
        @DisplayName("a UUID or a LocalDate that does not parse is FIELD_INVALID naming the property")
        void unparsableUuidOrLocalDateIsRefused() {
            assertThatThrownBy(() -> DynamicCriteriaBuilder.buildSingleValueCriteria(
                    template, Reading.class, Map.of("patientId", "not-a-uuid"), Set.of("patientId")))
                    .isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getDetails()).isEqualTo("patientId"));
            assertThatThrownBy(() -> DynamicCriteriaBuilder.buildSingleValueCriteria(
                    template, Reading.class, Map.of("measuredOn", "21/11/2026"), Set.of("measuredOn")))
                    .isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getDetails()).isEqualTo("measuredOn"));
        }

        @Test
        @DisplayName("a boolean is true or false, in any letter case")
        void booleanIsTrueOrFalse() {
            Criteria yes = DynamicCriteriaBuilder.buildSingleValueCriteria(
                    template, Reading.class, Map.of("active", "TRUE"), Set.of("active"));
            Criteria no = DynamicCriteriaBuilder.buildSingleValueCriteria(
                    template, Reading.class, Map.of("active", "false"), Set.of("active"));

            assertThat(yes.getValue()).isEqualTo(true);
            assertThat(no.getValue()).isEqualTo(false);
        }

        @ParameterizedTest
        @ValueSource(strings = {"yes", "1", "", "ture"})
        @DisplayName("any other boolean value is FIELD_INVALID naming the property, never read as false")
        void otherBooleanValueIsRefused(String value) {
            assertThatThrownBy(() -> DynamicCriteriaBuilder.buildSingleValueCriteria(
                    template, Reading.class, Map.of("active", value), Set.of("active")))
                    .isInstanceOfSatisfying(AppException.class, e -> {
                        assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID);
                        assertThat(e.getDetails()).isEqualTo("active");
                    });
            assertThatThrownBy(() -> DynamicCriteriaBuilder.buildListValueCriteria(
                    template, Reading.class, Map.of("active", List.of("true", value)), Set.of("active")))
                    .isInstanceOf(AppException.class);
        }

        @Test
        @DisplayName("no filters is the empty criteria")
        void noFiltersIsEmpty() {
            assertThat(DynamicCriteriaBuilder.buildSingleValueCriteria(template, Reading.class, Map.of(), Set.of("level"))
                    .isEmpty()).isTrue();
        }
    }
}
