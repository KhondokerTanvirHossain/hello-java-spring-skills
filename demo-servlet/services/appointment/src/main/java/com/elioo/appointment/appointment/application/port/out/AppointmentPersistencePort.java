package com.elioo.appointment.appointment.application.port.out;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import com.elioo.appointment.appointment.domain.Appointment;
import com.elioo.appointment.appointment.domain.AppointmentStatus;

/**
 * Storage for appointments (GUIDE §9), in domain types. Every read names whose it is: the patient
 * who owns it, or the doctor it is addressed to. Lists are latest start first.
 */
public interface AppointmentPersistencePort {

    Appointment create(Appointment appointment);

    /** One page of the patient's live appointments, with the total; {@code status} may be null. */
    Page<Appointment> findLiveByPatient(UUID patientId, AppointmentStatus status, Pageable pageable);

    /** Empty when the id does not exist, is deleted, or belongs to another patient. */
    Optional<Appointment> findLiveByIdAndPatient(UUID id, UUID patientId);

    /** One page of the live appointments addressed to the doctor, with the total; {@code status} may be null. */
    Page<Appointment> findLiveByDoctor(UUID doctorId, AppointmentStatus status, Pageable pageable);

    /** Empty when the id does not exist, is deleted, or is addressed to another doctor. */
    Optional<Appointment> findLiveByIdAndDoctor(UUID id, UUID doctorId);

    /**
     * Stores {@code next}'s status, only if the row is still in {@code expected}: a compare-and-set,
     * so two changes racing on one appointment cannot both win. The loser is
     * {@code APPOINTMENT_STATUS_CONFLICT}.
     */
    Appointment changeStatus(Appointment next, AppointmentStatus expected);
}
