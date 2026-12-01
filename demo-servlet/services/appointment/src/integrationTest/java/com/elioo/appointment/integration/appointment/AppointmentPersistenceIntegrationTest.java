package com.elioo.appointment.integration.appointment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import com.elioo.appointment.appointment.adapter.out.persistence.AppointmentPersistenceAdapter;
import com.elioo.appointment.appointment.application.port.out.AppointmentPersistencePort;
import com.elioo.appointment.appointment.domain.Appointment;
import com.elioo.appointment.appointment.domain.AppointmentStatus;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;
import com.elioo.appointment.integration.AbstractIntegrationTest;
import com.elioo.appointment.integration.ApiSteps;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * The adapter against real Postgres: the guarded status change, a constraint violation without
 * values (accepted: P17), and the CHECKs the domain's rules have in the table (GUIDE §9, §11).
 */
@DisplayName("Appointment persistence against real Postgres")
class AppointmentPersistenceIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private AppointmentPersistencePort port;

    private final Logger adapterLog = (Logger) LoggerFactory.getLogger(AppointmentPersistenceAdapter.class);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

    private UUID patientId;
    private UUID doctorId;

    @BeforeEach
    void setUp() {
        ApiSteps steps = new ApiSteps(restTestClient);
        patientId = UUID.fromString(steps.registerPatient("patient-a"));
        doctorId = UUID.fromString(steps.registerDoctor("doctor-a", "Cardiology"));
        logged.start();
        adapterLog.addAppender(logged);
    }

    @AfterEach
    void tearDown() {
        adapterLog.detachAppender(logged);
    }

    private Appointment stored() {
        Instant now = Instant.now();
        return port.create(Appointment.request(patientId, doctorId, now.plus(1, ChronoUnit.DAYS), "Follow-up", now));
    }

    @Test
    @DisplayName("of two changes that both read REQUESTED, the first wins and the second is APPOINTMENT_STATUS_CONFLICT")
    void secondChangeFromTheSameReadLoses() {
        Appointment read = stored();
        Appointment accepted = read.accept();
        Appointment cancelled = read.cancel();

        assertThat(port.changeStatus(accepted, AppointmentStatus.REQUESTED).getStatus()).isEqualTo(AppointmentStatus.CONFIRMED);
        assertThatThrownBy(() -> port.changeStatus(cancelled, AppointmentStatus.REQUESTED))
                .isInstanceOf(AppException.class)
                .satisfies(e -> assertThat(((AppException) e).getErrorCode()).isEqualTo(ErrorCode.APPOINTMENT_STATUS_CONFLICT));

        assertThat(port.findLiveByIdAndPatient(read.getId(), patientId))
                .hasValueSatisfying(now -> assertThat(now.getStatus()).as("the winner's status stays")
                        .isEqualTo(AppointmentStatus.CONFIRMED));
    }

    @Test
    @DisplayName("an appointment for a doctor that does not exist is CONFLICT, and neither the error nor the log carries a value")
    void missingDoctorIsConflictWithoutValues() {
        Instant now = Instant.now();
        UUID missing = UUID.fromString("00000000-0000-7000-8000-00000000dead");
        Appointment orphan = Appointment.request(patientId, missing, now.plus(1, ChronoUnit.DAYS), null, now);

        assertThatThrownBy(() -> port.create(orphan))
                .isInstanceOf(AppException.class)
                .satisfies(e -> {
                    assertThat(((AppException) e).getErrorCode()).isEqualTo(ErrorCode.CONFLICT);
                    assertThat(e.getCause()).as("the driver's exception, which carries the row's values, is not kept").isNull();
                });

        assertThat(logged.list).anySatisfy(event ->
                assertThat(event.getFormattedMessage()).contains("appointment_doctor_id_fkey"));
        assertThat(logged.list).allSatisfy(event -> {
            assertThat(event.getFormattedMessage()).doesNotContain("Key (").doesNotContain(missing.toString());
            assertThat(event.getThrowableProxy()).isNull();
        });
    }

    @Test
    @DisplayName("the table's CHECK refuses an unknown status, even past the service")
    void databaseRefusesUnknownStatus() {
        assertThatThrownBy(() -> jdbcClient.sql("""
                        INSERT INTO appointment.appointment
                            (id, patient_id, doctor_id, starts_at, status, created_by, created_at, updated_by, updated_at)
                        VALUES (:id, :p, :d, now() + interval '1 day', 'MAYBE', 'test', now(), 'test', now())
                        """)
                        .param("id", UUID.randomUUID())
                        .param("p", patientId)
                        .param("d", doctorId)
                        .update())
                .hasMessageContaining("appointment_status_chk");
    }

    @Test
    @DisplayName("the table's CHECK refuses a blank reason, which the domain stores as none")
    void databaseRefusesBlankReason() {
        assertThatThrownBy(() -> jdbcClient.sql("""
                        INSERT INTO appointment.appointment
                            (id, patient_id, doctor_id, starts_at, reason, status, created_by, created_at, updated_by, updated_at)
                        VALUES (:id, :p, :d, now() + interval '1 day', '   ', 'REQUESTED', 'test', now(), 'test', now())
                        """)
                        .param("id", UUID.randomUUID())
                        .param("p", patientId)
                        .param("d", doctorId)
                        .update())
                .hasMessageContaining("appointment_reason_chk");
    }

    @Test
    @DisplayName("a doctor-scoped read finds only the appointments addressed to that doctor")
    void doctorScopedRead() {
        Appointment saved = stored();
        UUID otherDoctor = UUID.fromString(new ApiSteps(restTestClient).registerDoctor("doctor-b", "Neurology"));

        assertThat(port.findLiveByIdAndDoctor(saved.getId(), doctorId)).isPresent();
        assertThat(port.findLiveByIdAndDoctor(saved.getId(), otherDoctor)).isEmpty();
    }

    @Test
    @DisplayName("a status change from a status the row is not in changes nothing (the status is in the match)")
    void changeFromAStaleStatusChangesNothing() {
        Appointment read = stored();

        assertThatThrownBy(() -> port.changeStatus(read.cancel(), AppointmentStatus.CONFIRMED))
                .isInstanceOf(AppException.class)
                .satisfies(e -> assertThat(((AppException) e).getErrorCode()).isEqualTo(ErrorCode.APPOINTMENT_STATUS_CONFLICT));
        assertThat(port.findLiveByIdAndPatient(read.getId(), patientId))
                .hasValueSatisfying(now -> assertThat(now.getStatus()).isEqualTo(AppointmentStatus.REQUESTED));
    }
}
