package com.elioo.appointment.appointment.adapter.out.messaging;

import org.springframework.stereotype.Component;

import com.elioo.appointment.appointment.application.port.out.AppointmentChangePort;
import com.elioo.appointment.appointment.domain.Appointment;
import com.elioo.appointment.core.messaging.ChangeType;
import com.elioo.appointment.core.messaging.OutboxWriter;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Writes an Appointment's change to the outbox, in the caller's transaction (GUIDE §16, accepted:
 * P50); the kit's relay sends it to {@code appointment.appointment.v1} ({@link #TOPIC}) later. The key is the id, the version the
 * appointment's version after the change, and the data its public view, {@link AppointmentChangedV1}
 * ({@code null} on {@code DELETED}, which a tombstone follows).
 *
 * <p>A failed write is {@code AppException(DATABASE_ERROR)} with the cause attached, logged here,
 * once, by id: the use case's transaction rolls back with it.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AppointmentChangeAdapter implements AppointmentChangePort {

    private final OutboxWriter outboxWriter;

    @Override
    public void changed(Appointment appointment, ChangeType change) {
        try {
            outboxWriter.write(TOPIC, appointment.getId(), change, appointment.getVersion(),
                    change.isDeleted() ? null : AppointmentChangedV1.of(appointment));
            log.debug("Appointment change written to the outbox: id={}, version={}, change={}",
                    appointment.getId(), appointment.getVersion(), change);
        } catch (AppException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("Appointment change not written to the outbox: id={}, change={}", appointment.getId(), change, e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to write the appointment change", e);
        }
    }
}
