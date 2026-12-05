package com.elioo.appointment.appointment.application.port.out;

import com.elioo.appointment.appointment.domain.Appointment;
import com.elioo.appointment.core.messaging.ChangeType;

import reactor.core.publisher.Mono;

/**
 * Publishes an Appointment's changes to {@code appointment.appointment.v1} (GUIDE §16, accepted:
 * P50). The use case calls it inside its transaction, after the persistence write and, for an
 * Idempotency-Key marked request, before {@code complete}: the change and its event commit together
 * or not at all.
 *
 * <p>The topic's changes: {@code CREATED} (a patient's request), and the status an appointment
 * moved to, {@link #CONFIRMED}, {@link #DECLINED} and {@link #CANCELLED}. A republish writes
 * {@code UPDATED}.
 */
public interface AppointmentChangePort {

    /** The topic this service owns for Appointment (spec §5.1): {@code <service>.<entity>.v<n>}. */
    String TOPIC = "appointment.appointment.v1";

    /** The doctor accepted the request. */
    ChangeType CONFIRMED = ChangeType.of("CONFIRMED");
    /** The doctor declined the request. */
    ChangeType DECLINED = ChangeType.of("DECLINED");
    /** The patient cancelled the appointment. */
    ChangeType CANCELLED = ChangeType.of("CANCELLED");

    /** The change {@code appointment} has just had, at its version after it. */
    Mono<Void> changed(Appointment appointment, ChangeType change);
}
