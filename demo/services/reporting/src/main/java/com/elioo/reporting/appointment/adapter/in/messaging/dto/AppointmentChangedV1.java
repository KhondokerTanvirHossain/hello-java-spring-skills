package com.elioo.reporting.appointment.adapter.in.messaging.dto;

import java.time.Instant;
import java.util.UUID;

/**
 * This service's copy of {@code appointment.appointment.v1}'s public view (GUIDE §16, accepted: P50):
 * appointment's {@code AppointmentChangedV1}, field for field. A field the owner adds later is ignored
 * when the event is read; a field the owner removes is a new topic version.
 *
 * @param appointmentId the Appointment's id, the event's key
 * @param doctorId      the doctor it is addressed to: the counts' grouping
 * @param patientId     the patient who owns it
 * @param startsAt      when it starts: its UTC day is the counts' day
 * @param status        the owner's {@code AppointmentStatus} name: REQUESTED and CONFIRMED count
 */
public record AppointmentChangedV1(
        UUID appointmentId,
        UUID doctorId,
        UUID patientId,
        Instant startsAt,
        String status
) {
}
