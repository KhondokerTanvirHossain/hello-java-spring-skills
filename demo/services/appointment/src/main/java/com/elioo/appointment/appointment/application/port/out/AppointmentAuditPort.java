package com.elioo.appointment.appointment.application.port.out;

import com.elioo.appointment.appointment.application.port.out.dto.AppointmentAuditView;
import com.elioo.appointment.core.audit.AuditAction;

import reactor.core.publisher.Mono;

/**
 * Records what is done to each Appointment in the audit trail (GUIDE §17, accepted: P46). The use case
 * calls it inside its transaction, after the persistence write it describes (a change) or after the
 * record was found (a sensitive read): the trail and the change commit or roll back together.
 */
public interface AppointmentAuditPort {

    /** A write: {@code before} is null on create, {@code after} null on delete. */
    Mono<Void> changed(AppointmentAuditView before, AppointmentAuditView after, AuditAction action);

    /** A sensitive read of one record, and why ({@code purpose}: one upper-case word, such as {@code VIEW_RECORD}). */
    Mono<Void> viewed(AppointmentAuditView view, String purpose);
}
