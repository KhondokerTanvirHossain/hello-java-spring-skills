package com.elioo.appointment.appointment.application.port.out;

import java.util.UUID;

import com.elioo.appointment.appointment.domain.Appointment;
import com.elioo.appointment.appointment.domain.AppointmentStatus;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Storage for appointments (GUIDE §9), in domain types. Every read names whose it is: the patient
 * who owns it, or the doctor it is addressed to.
 */
public interface AppointmentPersistencePort {

    Mono<Appointment> create(Appointment appointment);

    Flux<Appointment> findLiveByPatient(UUID patientId, AppointmentStatus status, int page, int size);

    Mono<Long> countLiveByPatient(UUID patientId, AppointmentStatus status);

    /** Empty when the id does not exist, is deleted, or belongs to another patient. */
    Mono<Appointment> findLiveByIdAndPatient(UUID id, UUID patientId);

    /**
     * {@link #findLiveByIdAndPatient} after locking the row ({@code SELECT … FOR UPDATE}) until the
     * caller's transaction ends: a change reads the appointment as the last committed change left it,
     * and writes its audit event in the order the changes commit. Errors outside a transaction.
     */
    Mono<Appointment> findLiveByIdAndPatientForUpdate(UUID id, UUID patientId);

    Flux<Appointment> findLiveByDoctor(UUID doctorId, AppointmentStatus status, int page, int size);

    Mono<Long> countLiveByDoctor(UUID doctorId, AppointmentStatus status);

    /** Empty when the id does not exist, is deleted, or is addressed to another doctor. */
    Mono<Appointment> findLiveByIdAndDoctor(UUID id, UUID doctorId);

    /** {@link #findLiveByIdAndDoctor} after locking the row until the caller's transaction ends, as for the patient. */
    Mono<Appointment> findLiveByIdAndDoctorForUpdate(UUID id, UUID doctorId);

    /**
     * Stores {@code next}'s status, only if the row is still in {@code expected}: a compare-and-set,
     * so two changes racing on one appointment cannot both win. The loser is
     * {@code APPOINTMENT_STATUS_CONFLICT}.
     */
    Mono<Appointment> changeStatus(Appointment next, AppointmentStatus expected);

    /**
     * Every patient's live appointments with an id after {@code afterId}, by id, at most
     * {@code size}: one page of a republish (GUIDE §16, accepted: P50). A system read with no caller:
     * only {@code AppointmentRepublishService} uses it, never a request. The page is locked
     * {@code FOR SHARE} until the caller's transaction ends, so each appointment is read at the
     * version of its last committed change.
     */
    Flux<Appointment> findLivePageAfter(UUID afterId, int size);
}
