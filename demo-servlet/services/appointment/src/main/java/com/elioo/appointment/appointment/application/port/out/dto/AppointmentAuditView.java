package com.elioo.appointment.appointment.application.port.out.dto;

import java.time.Instant;
import java.util.UUID;

import com.elioo.appointment.appointment.domain.AppointmentStatus;
import com.elioo.appointment.core.audit.AuditSubject;

/**
 * What the audit trail knows of an Appointment (GUIDE §17, accepted: P46): one component per field the
 * trail may show, in the order the event lists them. A record (decided: D5), never the domain: the
 * trail's shape changes on its own and the audit service reads it long after the domain moved on.
 *
 * <p>{@code patientId} is the data subject: every event about this patient is one search across
 * services. The appointment's own id is {@code id}. The reason is health data and is on the trail on
 * purpose: who changed what a patient told their doctor is what a dispute asks. No component is a
 * secret.
 */
public record AppointmentAuditView(
        UUID id,
        @AuditSubject UUID patientId,
        UUID doctorId,
        Instant startsAt,
        String reason,
        AppointmentStatus status) {
}
