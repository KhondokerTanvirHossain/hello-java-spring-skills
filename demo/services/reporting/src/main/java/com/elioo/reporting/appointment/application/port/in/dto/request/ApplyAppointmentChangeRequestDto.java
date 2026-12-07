package com.elioo.reporting.appointment.application.port.in.dto.request;

import java.time.Instant;
import java.util.UUID;

/**
 * One change of an Appointment to apply to this service's copy (GUIDE §16, accepted: P50), read from
 * its event by the listener. A record (decided: D5).
 *
 * @param id        the Appointment's id
 * @param version   its version after the change, from 1
 * @param deleted   whether the change is {@code DELETED}; the data fields are then null
 * @param doctorId  the doctor it is addressed to
 * @param patientId the patient who owns it
 * @param startsAt  when it starts
 * @param status    the owner's status name
 */
public record ApplyAppointmentChangeRequestDto(
        UUID id,
        long version,
        boolean deleted,
        UUID doctorId,
        UUID patientId,
        Instant startsAt,
        String status
) {
}
