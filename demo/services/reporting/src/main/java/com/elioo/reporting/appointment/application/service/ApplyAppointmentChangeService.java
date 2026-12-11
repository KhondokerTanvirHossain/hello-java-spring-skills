package com.elioo.reporting.appointment.application.service;

import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.elioo.reporting.appointment.application.port.in.ApplyAppointmentChangeUseCase;
import com.elioo.reporting.appointment.application.port.in.dto.request.ApplyAppointmentChangeRequestDto;
import com.elioo.reporting.appointment.application.port.out.AppointmentViewPort;
import com.elioo.reporting.appointment.domain.AppointmentView;
import com.elioo.reporting.core.util.exception.AppException;
import com.elioo.reporting.core.util.exception.ErrorCodes;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Implements {@link ApplyAppointmentChangeUseCase}: one version-conditional write per event (GUIDE
 * §16, accepted: P50). The rule is the domain's ({@link AppointmentView#create}); an event the rule
 * refuses is {@code FIELD_INVALID}, which the listener's error handler dead-letters after its
 * attempts, and a database that is down is {@code DATABASE_ERROR}, which it retries in place.
 *
 * <p>Logs follow GUIDE §7: DEBUG entry, WARN where an event is refused, INFO when the copy changed,
 * DEBUG when an older or repeated event changed nothing, DEBUG pass-through with
 * {@code ErrorCodes.of(e)}. Ids and versions only (accepted: P32).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ApplyAppointmentChangeService implements ApplyAppointmentChangeUseCase {

    private final AppointmentViewPort appointmentViewPort;

    @Override
    @Transactional
    public Mono<Void> apply(ApplyAppointmentChangeRequestDto change) {
        log.debug("Applying appointment change: id={}, version={}, deleted={}",
                change.id(), change.version(), change.deleted());
        return Mono.defer(() -> write(change))
                .doOnSuccess(changed -> {
                    if (Boolean.TRUE.equals(changed)) {
                        log.info("Appointment copy updated: id={}, version={}, deleted={}",
                                change.id(), change.version(), change.deleted());
                    } else {
                        log.debug("Appointment change older than the copy, ignored: id={}, version={}",
                                change.id(), change.version());
                    }
                })
                .doOnError(e -> log.debug("Applying appointment change failed: id={}, error={}",
                        change.id(), ErrorCodes.of(e)))
                .then();
    }

    @Override
    @Transactional
    public Mono<Void> removeTombstoned(UUID id) {
        log.debug("Removing deleted appointment copy: id={}", id);
        return appointmentViewPort.removeTombstoned(id)
                .doOnSuccess(removed -> log.info("Appointment tombstone applied: id={}, removed={}", id, removed))
                .doOnError(e -> log.debug("Removing deleted appointment copy failed: id={}, error={}",
                        id, ErrorCodes.of(e)))
                .then();
    }

    /** The rule first, then one write; true when it changed the copy. */
    private Mono<Boolean> write(ApplyAppointmentChangeRequestDto change) {
        AppointmentView view = null;
        try {
            if (change.deleted()) {
                AppointmentView.requireIdentity(change.id(), change.version());
            } else {
                view = AppointmentView.create(change.id(), change.version(), change.doctorId(), change.patientId(),
                        change.startsAt(), change.status());
            }
        } catch (AppException e) {
            log.warn("Appointment change refused: id={}, version={}, code={}", change.id(), change.version(),
                    e.getErrorCode());
            return Mono.error(e);
        }
        return change.deleted()
                ? appointmentViewPort.markDeleted(change.id(), change.version())
                : appointmentViewPort.upsert(view);
    }
}
