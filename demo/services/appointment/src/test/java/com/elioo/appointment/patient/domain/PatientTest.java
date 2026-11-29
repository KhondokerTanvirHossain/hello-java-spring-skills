package com.elioo.appointment.patient.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

/** A patient profile's rules, both directions, at their boundaries (GUIDE §5, §11). */
@DisplayName("Patient")
class PatientTest {

    private static final LocalDate TODAY = LocalDate.parse("2026-11-30");

    private static ErrorCode codeOf(Runnable change) {
        AppException[] caught = new AppException[1];
        assertThatThrownBy(change::run).isInstanceOfSatisfying(AppException.class, e -> caught[0] = e);
        return caught[0].getErrorCode();
    }

    @Nested
    @DisplayName("register()")
    class Register {

        @Test
        @DisplayName("accepts a date of birth of today and strips the name")
        void acceptsToday() {
            Patient patient = Patient.register("user-a", "  Rahim Uddin ", TODAY, TODAY);

            assertThat(patient.getFullName()).isEqualTo("Rahim Uddin");
            assertThat(patient.getDateOfBirth()).isEqualTo(TODAY);
            assertThat(patient.getUserId()).isEqualTo("user-a");
            assertThat(patient.getId().version()).isEqualTo(7);
        }

        @Test
        @DisplayName("refuses a date of birth of tomorrow")
        void refusesTomorrow() {
            assertThat(codeOf(() -> Patient.register("user-a", "Rahim", TODAY.plusDays(1), TODAY)))
                    .isEqualTo(ErrorCode.PATIENT_DATE_OF_BIRTH_IN_FUTURE);
        }

        @Test
        @DisplayName("accepts a name of exactly the maximum length")
        void acceptsLongestName() {
            String longest = "a".repeat(Patient.NAME_MAX_LENGTH);

            assertThat(Patient.register("user-a", longest, TODAY, TODAY).getFullName()).hasSize(Patient.NAME_MAX_LENGTH);
        }

        @Test
        @DisplayName("refuses a blank name and one character over the maximum")
        void refusesBlankAndTooLongNames() {
            String tooLong = "a".repeat(Patient.NAME_MAX_LENGTH + 1);

            assertThat(codeOf(() -> Patient.register("user-a", "   ", TODAY, TODAY))).isEqualTo(ErrorCode.FIELD_INVALID);
            assertThat(codeOf(() -> Patient.register("user-a", tooLong, TODAY, TODAY))).isEqualTo(ErrorCode.FIELD_INVALID);
        }

        @Test
        @DisplayName("refuses a missing date of birth")
        void refusesMissingDateOfBirth() {
            assertThat(codeOf(() -> Patient.register("user-a", "Rahim", null, TODAY))).isEqualTo(ErrorCode.FIELD_INVALID);
        }
    }

    @Nested
    @DisplayName("withProfile()")
    class WithProfile {

        @Test
        @DisplayName("keeps the id and subject and applies the same rules")
        void appliesSameRules() {
            Patient patient = Patient.register("user-a", "Rahim", LocalDate.parse("1990-04-12"), TODAY);

            Patient changed = patient.withProfile("Rahim Uddin", LocalDate.parse("1990-04-13"), TODAY);

            assertThat(changed.getId()).isEqualTo(patient.getId());
            assertThat(changed.getUserId()).isEqualTo("user-a");
            assertThat(changed.getFullName()).isEqualTo("Rahim Uddin");
            assertThat(codeOf(() -> patient.withProfile("Rahim", TODAY.plusDays(1), TODAY)))
                    .isEqualTo(ErrorCode.PATIENT_DATE_OF_BIRTH_IN_FUTURE);
        }
    }

    @Test
    @DisplayName("toString() prints the id only, never the name or date of birth")
    void toStringPrintsIdOnly() {
        Patient patient = Patient.register("user-a", "Rahim Uddin", LocalDate.parse("1990-04-12"), TODAY);

        assertThat(patient.toString())
                .isEqualTo("Patient[id=" + patient.getId() + "]")
                .doesNotContain("Rahim")
                .doesNotContain("1990");
    }
}
