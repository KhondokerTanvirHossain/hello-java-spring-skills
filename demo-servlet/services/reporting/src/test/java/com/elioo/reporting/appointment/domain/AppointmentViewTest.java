package com.elioo.reporting.appointment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import com.elioo.reporting.core.util.exception.AppException;
import com.elioo.reporting.core.validation.ErrorCode;

/** The copy's rule at its exact boundaries, both directions (GUIDE §5, §11, §16). */
@DisplayName("AppointmentView")
class AppointmentViewTest {

    private static final UUID ID = UUID.fromString("00000000-0000-7000-8000-0000000000aa");
    private static final UUID DOCTOR_ID = UUID.fromString("00000000-0000-7000-8000-000000000002");
    private static final UUID PATIENT_ID = UUID.fromString("00000000-0000-7000-8000-000000000001");
    private static final Instant STARTS_AT = Instant.parse("2026-12-03T09:30:00Z");
    private static final String STATUS = "REQUESTED";

    private static void refusedAsFieldInvalid(Executable create) {
        assertThatThrownBy(create::execute)
                .isInstanceOf(AppException.class)
                .extracting(e -> ((AppException) e).getErrorCode())
                .isEqualTo(ErrorCode.FIELD_INVALID);
    }

    @Nested
    @DisplayName("create()")
    class Create {

        @Test
        @DisplayName("accepts version 1, the first version an entity has")
        void acceptsVersionOne() {
            AppointmentView view = AppointmentView.create(ID, 1, DOCTOR_ID, PATIENT_ID, STARTS_AT, STATUS);

            assertThat(view.getId()).isEqualTo(ID);
            assertThat(view.getVersion()).isEqualTo(1L);
            assertThat(view.getDoctorId()).isEqualTo(DOCTOR_ID);
            assertThat(view.getPatientId()).isEqualTo(PATIENT_ID);
            assertThat(view.getStartsAt()).isEqualTo(STARTS_AT);
            assertThat(view.getStatus()).isEqualTo(STATUS);
        }

        @Test
        @DisplayName("refuses version 0")
        void refusesVersionZero() {
            refusedAsFieldInvalid(() -> AppointmentView.create(ID, 0, DOCTOR_ID, PATIENT_ID, STARTS_AT, STATUS));
        }

        @Test
        @DisplayName("refuses a missing id")
        void refusesMissingId() {
            refusedAsFieldInvalid(() -> AppointmentView.create(null, 1, DOCTOR_ID, PATIENT_ID, STARTS_AT, STATUS));
        }

        @Test
        @DisplayName("refuses a missing data field: a live copy has every one")
        void refusesMissingData() {
            refusedAsFieldInvalid(() -> AppointmentView.create(ID, 1, null, PATIENT_ID, STARTS_AT, STATUS));
            refusedAsFieldInvalid(() -> AppointmentView.create(ID, 1, DOCTOR_ID, null, STARTS_AT, STATUS));
            refusedAsFieldInvalid(() -> AppointmentView.create(ID, 1, DOCTOR_ID, PATIENT_ID, null, STATUS));
            refusedAsFieldInvalid(() -> AppointmentView.create(ID, 1, DOCTOR_ID, PATIENT_ID, STARTS_AT, null));
        }
    }

    @Nested
    @DisplayName("requireIdentity()")
    class RequireIdentity {

        @Test
        @DisplayName("accepts an id with version 1")
        void acceptsVersionOne() {
            AppointmentView.requireIdentity(ID, 1);
        }

        @Test
        @DisplayName("refuses version 0 and a missing id")
        void refusesVersionZeroAndMissingId() {
            refusedAsFieldInvalid(() -> AppointmentView.requireIdentity(ID, 0));
            refusedAsFieldInvalid(() -> AppointmentView.requireIdentity(null, 1));
        }
    }

    @Test
    @DisplayName("toString() prints the id only, never the values")
    void toStringPrintsIdOnly() {
        AppointmentView view = AppointmentView.create(ID, 3, DOCTOR_ID, PATIENT_ID, STARTS_AT, STATUS);

        assertThat(view.toString())
                .isEqualTo("AppointmentView[id=" + ID + "]")
                .doesNotContain(DOCTOR_ID.toString())
                .doesNotContain(PATIENT_ID.toString())
                .doesNotContain(STATUS);
    }
}
