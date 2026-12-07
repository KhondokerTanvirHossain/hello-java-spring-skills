package com.elioo.appointment.appointment.adapter.out.persistence.repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Pageable;
import org.springframework.data.relational.core.query.Criteria;

import com.elioo.appointment.appointment.adapter.out.persistence.entity.AppointmentEntity;

/**
 * What the owned repository cannot say: the doctor's side of an appointment, a status change that
 * only lands if the status is still the one the caller read, and the republish read across every
 * owner. Live rows only.
 */
public interface AppointmentRepositoryCustom {

    /** The live row with this id, if it is addressed to this doctor. */
    Optional<AppointmentEntity> findLiveByIdAndDoctor(UUID id, UUID doctorId);

    /**
     * {@link #findLiveByIdAndDoctor} after locking the row ({@code SELECT … FOR UPDATE}), as the base
     * layer's {@code findOwnedForUpdate} does for the patient; refuses outside a transaction.
     */
    Optional<AppointmentEntity> findLiveByIdAndDoctorForUpdate(UUID id, UUID doctorId);

    /** This doctor's live rows matching the criteria, one page. */
    List<AppointmentEntity> selectForDoctor(UUID doctorId, Criteria criteria, Pageable pageable);

    /** Number of this doctor's live rows matching the criteria. */
    long countForDoctor(UUID doctorId, Criteria criteria);

    /**
     * Sets {@code status} to {@code to} on the live row of this patient and doctor whose status is
     * still {@code from}, stamping the audit columns; {@code NOT_FOUND} when no such row remains.
     */
    AppointmentEntity changeStatus(UUID id, UUID patientId, UUID doctorId, String from, String to);

    /**
     * Every owner's live rows with an id after {@code afterId}, by id, at most {@code size}: one page
     * of a republish (GUIDE §16, accepted: P50). The rows are locked {@code FOR SHARE} first and read
     * after, in the caller's transaction, so a change written but not yet committed is read once it
     * commits, at its new version, and a later change waits for the page's transaction.
     */
    List<AppointmentEntity> selectLivePageAfter(UUID afterId, int size);
}
