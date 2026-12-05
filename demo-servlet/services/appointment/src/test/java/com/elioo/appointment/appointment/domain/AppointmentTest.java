package com.elioo.appointment.appointment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

/** The appointment's rules, in both directions, at their exact boundaries (GUIDE §5, §11). */
@DisplayName("Appointment")
class AppointmentTest {

    private static final UUID PATIENT_ID = UUID.fromString("00000000-0000-7000-8000-000000000001");
    private static final UUID DOCTOR_ID = UUID.fromString("00000000-0000-7000-8000-000000000002");
    private static final UUID APPOINTMENT_ID = UUID.fromString("00000000-0000-7000-8000-0000000000aa");
    private static final Instant NOW = Instant.parse("2026-11-30T08:00:00Z");
    /** A stored appointment's publish counter (P50): some changes after its request. */
    private static final long STORED_VERSION = 4L;

    private static Appointment in(AppointmentStatus status) {
        return Appointment.restore(APPOINTMENT_ID, STORED_VERSION, PATIENT_ID, DOCTOR_ID, NOW.plusSeconds(3600), "checkup", status,
                "user-a", NOW, "user-a", NOW, null);
    }

    private static void assertConflict(Runnable change) {
        assertThatThrownBy(change::run)
                .isInstanceOf(AppException.class)
                .extracting(e -> ((AppException) e).getErrorCode())
                .isEqualTo(ErrorCode.APPOINTMENT_STATUS_CONFLICT);
    }

    @Nested
    @DisplayName("request()")
    class Request {

        @Test
        @DisplayName("accepts a start one second after now, as REQUESTED with a UUIDv7 id")
        void acceptsStartJustAfterNow() {
            Appointment requested = Appointment.request(PATIENT_ID, DOCTOR_ID, NOW.plusSeconds(1), "checkup", NOW);

            assertThat(requested.getStatus()).isEqualTo(AppointmentStatus.REQUESTED);
            assertThat(requested.getPatientId()).isEqualTo(PATIENT_ID);
            assertThat(requested.getDoctorId()).isEqualTo(DOCTOR_ID);
            assertThat(requested.getId().version()).isEqualTo(7);
            assertThat(requested.getVersion()).as("a new appointment starts at version 1 (P50)").isEqualTo(1L);
        }

        @Test
        @DisplayName("refuses a start exactly at now")
        void refusesStartAtNow() {
            assertThatThrownBy(() -> Appointment.request(PATIENT_ID, DOCTOR_ID, NOW, null, NOW))
                    .isInstanceOf(AppException.class)
                    .extracting(e -> ((AppException) e).getErrorCode())
                    .isEqualTo(ErrorCode.APPOINTMENT_START_NOT_IN_FUTURE);
        }

        @Test
        @DisplayName("refuses a start in the past")
        void refusesStartInPast() {
            assertThatThrownBy(() -> Appointment.request(PATIENT_ID, DOCTOR_ID, NOW.minusSeconds(60), null, NOW))
                    .isInstanceOf(AppException.class)
                    .extracting(e -> ((AppException) e).getErrorCode())
                    .isEqualTo(ErrorCode.APPOINTMENT_START_NOT_IN_FUTURE);
        }

        @Test
        @DisplayName("accepts a reason of exactly the maximum length, and no reason at all")
        void acceptsMaximumReasonAndNone() {
            String longest = "a".repeat(Appointment.REASON_MAX_LENGTH);

            assertThat(Appointment.request(PATIENT_ID, DOCTOR_ID, NOW.plusSeconds(60), longest, NOW).getReason())
                    .hasSize(Appointment.REASON_MAX_LENGTH);
            assertThat(Appointment.request(PATIENT_ID, DOCTOR_ID, NOW.plusSeconds(60), "  ", NOW).getReason())
                    .as("a blank reason is stored as none")
                    .isNull();
        }

        @Test
        @DisplayName("refuses a reason one character over the maximum")
        void refusesReasonOverMaximum() {
            String tooLong = "a".repeat(Appointment.REASON_MAX_LENGTH + 1);

            assertThatThrownBy(() -> Appointment.request(PATIENT_ID, DOCTOR_ID, NOW.plusSeconds(60), tooLong, NOW))
                    .isInstanceOf(AppException.class)
                    .extracting(e -> ((AppException) e).getErrorCode())
                    .isEqualTo(ErrorCode.FIELD_INVALID);
        }
    }

    @Nested
    @DisplayName("accept()")
    class Accept {

        @Test
        @DisplayName("confirms a requested appointment and keeps everything else")
        void confirmsRequested() {
            Appointment confirmed = in(AppointmentStatus.REQUESTED).accept();

            assertThat(confirmed.getStatus()).isEqualTo(AppointmentStatus.CONFIRMED);
            assertThat(confirmed.getId()).isEqualTo(APPOINTMENT_ID);
            assertThat(confirmed.getStartsAt()).isEqualTo(NOW.plusSeconds(3600));
            assertThat(confirmed.getVersion()).as("the write, not the step, moves the version").isEqualTo(STORED_VERSION);
        }

        @ParameterizedTest
        @EnumSource(value = AppointmentStatus.class, names = "REQUESTED", mode = EnumSource.Mode.EXCLUDE)
        @DisplayName("refuses every status but REQUESTED")
        void refusesOtherStatuses(AppointmentStatus status) {
            assertConflict(() -> in(status).accept());
        }
    }

    @Nested
    @DisplayName("decline()")
    class Decline {

        @Test
        @DisplayName("declines a requested appointment")
        void declinesRequested() {
            Appointment declined = in(AppointmentStatus.REQUESTED).decline();

            assertThat(declined.getStatus()).isEqualTo(AppointmentStatus.DECLINED);
            assertThat(declined.getVersion()).isEqualTo(STORED_VERSION);
        }

        @ParameterizedTest
        @EnumSource(value = AppointmentStatus.class, names = "REQUESTED", mode = EnumSource.Mode.EXCLUDE)
        @DisplayName("refuses every status but REQUESTED")
        void refusesOtherStatuses(AppointmentStatus status) {
            assertConflict(() -> in(status).decline());
        }
    }

    @Nested
    @DisplayName("cancel()")
    class Cancel {

        @ParameterizedTest
        @EnumSource(value = AppointmentStatus.class, names = {"REQUESTED", "CONFIRMED"})
        @DisplayName("cancels a requested or confirmed appointment")
        void cancelsOpen(AppointmentStatus status) {
            Appointment cancelled = in(status).cancel();

            assertThat(cancelled.getStatus()).isEqualTo(AppointmentStatus.CANCELLED);
            assertThat(cancelled.getVersion()).isEqualTo(STORED_VERSION);
        }

        @ParameterizedTest
        @EnumSource(value = AppointmentStatus.class, names = {"DECLINED", "CANCELLED"})
        @DisplayName("refuses a declined or already cancelled appointment")
        void refusesClosed(AppointmentStatus status) {
            assertConflict(() -> in(status).cancel());
        }
    }

    @Test
    @DisplayName("toString() prints the id only, never the reason or the patient")
    void toStringPrintsIdOnly() {
        assertThat(in(AppointmentStatus.REQUESTED).toString())
                .isEqualTo("Appointment[id=" + APPOINTMENT_ID + "]")
                .doesNotContain("checkup")
                .doesNotContain(PATIENT_ID.toString());
    }
}
