package com.elioo.appointment.appointment.adapter.out.messaging;

import java.util.UUID;

import org.springframework.stereotype.Component;

import com.elioo.appointment.appointment.application.port.out.AppointmentAuditPort;
import com.elioo.appointment.appointment.application.port.out.dto.AppointmentAuditView;
import com.elioo.appointment.core.audit.AuditAction;
import com.elioo.appointment.core.audit.AuditOutbox;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Writes an audited record's audit events (Appointment) to the outbox, in the caller's transaction (GUIDE §17, accepted:
 * P46); the kit's relay sends them to the service's audit topic later. The entity type is
 * {@code appointment}, the entity id the view's id.
 *
 * <p>A failed write is {@code AppException(DATABASE_ERROR)} with the cause attached, logged here, once,
 * by id and never with a value: the use case's transaction rolls back with it.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AppointmentAuditAdapter implements AppointmentAuditPort {

    private static final String ENTITY_TYPE = "appointment";

    private final AuditOutbox auditOutbox;

    @Override
    public Mono<Void> changed(AppointmentAuditView before, AppointmentAuditView after, AuditAction action) {
        UUID id = (after != null ? after : before).id();
        return auditOutbox.changed(ENTITY_TYPE, id, before, after, action)
                .doOnSuccess(written -> log.debug("Appointment change audited: id={}, action={}", id, action.name()))
                .doOnError(e -> !(e instanceof AppException),
                        e -> log.error("Appointment change not audited: id={}, action={}", id, action.name(), e))
                .onErrorMap(e -> !(e instanceof AppException),
                        e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to write the appointment audit event", e));
    }

    @Override
    public Mono<Void> viewed(AppointmentAuditView view, String purpose) {
        return auditOutbox.viewed(ENTITY_TYPE, view.id(), view, purpose)
                .doOnSuccess(written -> log.debug("Appointment view audited: id={}, purpose={}", view.id(), purpose))
                .doOnError(e -> !(e instanceof AppException),
                        e -> log.error("Appointment view not audited: id={}, purpose={}", view.id(), purpose, e))
                .onErrorMap(e -> !(e instanceof AppException),
                        e -> new AppException(ErrorCode.DATABASE_ERROR, "Failed to write the appointment audit event", e));
    }
}
