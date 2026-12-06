package com.elioo.appointment.appointment.application.port.out;

import java.util.List;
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
    /**
     * {@link #findLiveByIdAndPatient} after locking the row ({@code SELECT … FOR UPDATE}) until the
     * caller's transaction ends: a change reads the appointment as the last committed change left it,
     * and writes its audit event in the order the changes commit. Refuses outside a transaction.
     */
    Optional<Appointment> findLiveByIdAndPatientForUpdate(UUID id, UUID patientId);

    Page<Appointment> findLiveByDoctor(UUID doctorId, AppointmentStatus status, Pageable pageable);

    /** Empty when the id does not exist, is deleted, or is addressed to another doctor. */
    Optional<Appointment> findLiveByIdAndDoctor(UUID id, UUID doctorId);

    /** {@link #findLiveByIdAndDoctor} after locking the row until the caller's transaction ends, as for the patient. */
    Optional<Appointment> findLiveByIdAndDoctorForUpdate(UUID id, UUID doctorId);

    /**
     * Stores {@code next}'s status, only if the row is still in {@code expected}: a compare-and-set,
     * so two changes racing on one appointment cannot both win. The loser is
     * {@code APPOINTMENT_STATUS_CONFLICT}.
     */
    Appointment changeStatus(Appointment next, AppointmentStatus expected);

    /**
     * Every patient's live appointments with an id after {@code afterId}, by id, at most
     * {@code size}: one page of a republish (GUIDE §16, accepted: P50). A system read with no caller:
     * only {@code AppointmentRepublishService} uses it, never a request. The page is locked
     * {@code FOR SHARE} until the caller's transaction ends, so each appointment is read at the
     * version of its last committed change.
     */
    List<Appointment> findLivePageAfter(UUID afterId, int size);
}
