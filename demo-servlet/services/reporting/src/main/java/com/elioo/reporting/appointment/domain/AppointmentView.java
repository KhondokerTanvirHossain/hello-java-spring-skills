package com.elioo.reporting.appointment.domain;

import java.time.Instant;
import java.util.UUID;

import com.elioo.reporting.core.base.BaseDomain;
import com.elioo.reporting.core.util.exception.AppException;
import com.elioo.reporting.core.validation.ErrorCode;

import lombok.Getter;

/**
 * This service's copy of an Appointment (GUIDE §5, §16, accepted: P50): only the fields the daily
 * counts read, at the version of the last event applied. The owner's id is its id. Always valid
 * (decided: D5, D6): {@link #create} applies the rule; no setters. {@code toString()} prints the id
 * only.
 *
 * <p>The status is the owner's {@code AppointmentStatus} name, kept as text: the enum is
 * appointment's, and a status it adds later is copied, not refused.
 */
@Getter
public final class AppointmentView implements BaseDomain {

    private final UUID id;
    private final long version;
    private final UUID doctorId;
    private final UUID patientId;
    private final Instant startsAt;
    private final String status;

    private AppointmentView(UUID id, long version, UUID doctorId, UUID patientId, Instant startsAt, String status) {
        this.id = id;
        this.version = version;
        this.doctorId = doctorId;
        this.patientId = patientId;
        this.startsAt = startsAt;
        this.status = status;
    }

    /**
     * The copy an event describes; refuses a missing id, a version below 1 or a missing data field
     * with {@code FIELD_INVALID}. The view table's CHECK mirrors the data rule.
     */
    public static AppointmentView create(UUID id, long version, UUID doctorId, UUID patientId, Instant startsAt,
            String status) {
        requireIdentity(id, version);
        if (doctorId == null || patientId == null || startsAt == null || status == null) {
            throw new AppException(ErrorCode.FIELD_INVALID, "A live Appointment copy has every data field");
        }
        return new AppointmentView(id, version, doctorId, patientId, startsAt, status);
    }

    /** What every event of an Appointment has, a {@code DELETED} one included: its id and a version from 1. */
    public static void requireIdentity(UUID id, long version) {
        if (id == null || version < 1) {
            throw new AppException(ErrorCode.FIELD_INVALID, "An Appointment change has an id and a version from 1");
        }
    }

    @Override
    public String toString() {
        return "AppointmentView[id=" + id + "]";
    }
}
