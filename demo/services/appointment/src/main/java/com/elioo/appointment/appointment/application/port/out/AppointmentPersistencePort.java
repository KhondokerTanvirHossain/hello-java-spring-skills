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

    Flux<Appointment> findLiveByDoctor(UUID doctorId, AppointmentStatus status, int page, int size);

    Mono<Long> countLiveByDoctor(UUID doctorId, AppointmentStatus status);

    /** Empty when the id does not exist, is deleted, or is addressed to another doctor. */
    Mono<Appointment> findLiveByIdAndDoctor(UUID id, UUID doctorId);

    /**
     * Stores {@code next}'s status, only if the row is still in {@code expected}: a compare-and-set,
     * so two changes racing on one appointment cannot both win. The loser is
     * {@code APPOINTMENT_STATUS_CONFLICT}.
     */
    Mono<Appointment> changeStatus(Appointment next, AppointmentStatus expected);
}
