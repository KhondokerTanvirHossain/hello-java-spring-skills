package com.elioo.appointment.appointment.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

import com.elioo.appointment.core.base.BaseDomain;
import com.elioo.appointment.core.util.Ids;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

import lombok.Getter;

/**
 * A patient's request to see a doctor at a moment, and what became of it (GUIDE §5). Always valid
 * (decided: D5, D6):
 *
 * <ul>
 *   <li>{@link #request} applies the rules of a new appointment: it starts after now, and its
 *       reason fits; {@link #restore} rebuilds a stored row, which passed them when written.</li>
 *   <li>{@link #accept}, {@link #decline} and {@link #cancel} return the appointment in its next
 *       status, or refuse with {@code APPOINTMENT_STATUS_CONFLICT}; nothing else changes it.</li>
 *   <li>{@code version} is the publish counter (GUIDE §16, accepted: P50): 1 at {@link #request},
 *       read back by {@link #restore}, and kept by the status steps; the persistence write that
 *       stores a change moves it.</li>
 *   <li>{@code toString()} prints the id only: the reason is health data.</li>
 * </ul>
 */
@Getter
public final class Appointment implements BaseDomain {

    /** The longest reason a patient may give; the table's CHECK holds the same number. */
    public static final int REASON_MAX_LENGTH = 500;

    private final UUID id;
    private final long version;              // the publish counter (P50): 1 at request, +1 per stored change
    private final UUID patientId;
    private final UUID doctorId;
    private final Instant startsAt;
    private final String reason;
    private final AppointmentStatus status;
    private final String createdBy;
    private final Instant createdAt;
    private final String updatedBy;
    private final Instant updatedAt;
    private final Instant deletedAt;

    private Appointment(UUID id, long version, UUID patientId, UUID doctorId, Instant startsAt, String reason,
                        AppointmentStatus status, String createdBy, Instant createdAt, String updatedBy,
                        Instant updatedAt, Instant deletedAt) {
        this.id = id;
        this.version = version;
        this.patientId = patientId;
        this.doctorId = doctorId;
        this.startsAt = startsAt;
        this.reason = reason;
        this.status = status;
        this.createdBy = createdBy;
        this.createdAt = createdAt;
        this.updatedBy = updatedBy;
        this.updatedAt = updatedAt;
        this.deletedAt = deletedAt;
    }

    /**
     * A new appointment request: any day, any time, as long as it starts after {@code now}. A blank
     * reason is stored as none.
     */
    public static Appointment request(UUID patientId, UUID doctorId, Instant startsAt, String reason, Instant now) {
        Objects.requireNonNull(patientId, "patientId");
        Objects.requireNonNull(doctorId, "doctorId");
        Objects.requireNonNull(startsAt, "startsAt");
        Objects.requireNonNull(now, "now");
        if (!startsAt.isAfter(now)) {
            throw new AppException(ErrorCode.APPOINTMENT_START_NOT_IN_FUTURE);
        }
        String given = reason == null || reason.isBlank() ? null : reason.strip();
        if (given != null && given.length() > REASON_MAX_LENGTH) {
            throw new AppException(ErrorCode.FIELD_INVALID, "reason");
        }
        return new Appointment(Ids.newId(), 1L, patientId, doctorId, startsAt, given, AppointmentStatus.REQUESTED,
                null, null, null, null, null);
    }

    /** A stored row, rebuilt by the persistence adapter. */
    public static Appointment restore(UUID id, long version, UUID patientId, UUID doctorId, Instant startsAt,
                                      String reason, AppointmentStatus status, String createdBy, Instant createdAt,
                                      String updatedBy, Instant updatedAt, Instant deletedAt) {
        return new Appointment(id, version, patientId, doctorId, startsAt, reason, status, createdBy, createdAt,
                updatedBy, updatedAt, deletedAt);
    }

    /** The doctor accepts: REQUESTED becomes CONFIRMED. */
    public Appointment accept() {
        return moveTo(AppointmentStatus.CONFIRMED);
    }

    /** The doctor declines: REQUESTED becomes DECLINED. */
    public Appointment decline() {
        return moveTo(AppointmentStatus.DECLINED);
    }

    /** The patient cancels: REQUESTED or CONFIRMED becomes CANCELLED. */
    public Appointment cancel() {
        return moveTo(AppointmentStatus.CANCELLED);
    }

    private Appointment moveTo(AppointmentStatus next) {
        if (!status.canBecome(next)) {
            throw new AppException(ErrorCode.APPOINTMENT_STATUS_CONFLICT);
        }
        return new Appointment(id, version, patientId, doctorId, startsAt, reason, next, createdBy, createdAt,
                updatedBy, updatedAt, deletedAt);
    }

    @Override
    public String toString() {
        return "Appointment[id=" + id + "]";
    }
}
