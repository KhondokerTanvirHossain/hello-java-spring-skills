package com.elioo.appointment.appointment.adapter.out.messaging;

import java.time.Instant;
import java.util.UUID;

import com.elioo.appointment.appointment.domain.Appointment;

/**
 * An Appointment as {@code appointment.appointment.v1} publishes it (GUIDE §16, accepted: P50): the
 * event's {@code data}, the topic's public view, never the table's shape. Consumers copy this record
 * into their own code; {@code contracts/appointment.appointment.v1.json} is its checked-in example.
 *
 * <p>Only what consumers need, and no personal data a consumer has no use for: the reason is health
 * data and stays out. Adding an optional field is not a breaking change; any other change to this
 * record is a new topic version ({@code AppointmentChangedV2} on {@code appointment.appointment.v2}),
 * published alongside this one.
 *
 * @param appointmentId the appointment's id, the event's key
 * @param doctorId      the doctor it is addressed to
 * @param patientId     the patient who owns it
 * @param startsAt      when it starts
 * @param status        the {@code AppointmentStatus} name
 */
public record AppointmentChangedV1(
        UUID appointmentId,
        UUID doctorId,
        UUID patientId,
        Instant startsAt,
        String status
) {

    public static AppointmentChangedV1 of(Appointment appointment) {
        return new AppointmentChangedV1(appointment.getId(), appointment.getDoctorId(), appointment.getPatientId(),
                appointment.getStartsAt(), appointment.getStatus().name());
    }
}
