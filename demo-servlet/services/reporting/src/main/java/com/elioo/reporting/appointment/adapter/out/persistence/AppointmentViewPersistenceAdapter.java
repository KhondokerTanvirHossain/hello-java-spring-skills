package com.elioo.reporting.appointment.adapter.out.persistence;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import com.elioo.reporting.appointment.adapter.out.persistence.mapper.AppointmentViewEntityMapper;
import com.elioo.reporting.appointment.adapter.out.persistence.repository.AppointmentViewJdbcRepository;
import com.elioo.reporting.appointment.application.port.out.AppointmentViewPort;
import com.elioo.reporting.appointment.domain.AppointmentView;
import com.elioo.reporting.appointment.domain.DailyCount;
import com.elioo.reporting.core.util.exception.AppException;
import com.elioo.reporting.core.util.exception.ErrorCodes;
import com.elioo.reporting.core.validation.ErrorCode;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Spring Data JDBC persistence adapter for the Appointment copy (GUIDE §9, §16, accepted: P50).
 *
 * <p>A constraint violation becomes {@code AppException(CONFLICT)}, logged by constraint name
 * without the driver's exception (P17): the listener dead-letters the event, it is not an outage.
 * Every other failure becomes {@code AppException(DATABASE_ERROR)} with the cause attached, logged
 * here, once, with the stack trace: the listener pauses and retries it in place, and the report
 * answers 500. A bug here is treated as an outage on purpose (GUIDE §16): a stalled partition raises
 * an alert, while an outage taken for poison would dead-letter real data. An {@code AppException}
 * passes through as it is. Writes and reads log ids at DEBUG, never values.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AppointmentViewPersistenceAdapter implements AppointmentViewPort {

    private final AppointmentViewJdbcRepository repository;
    private final AppointmentViewEntityMapper mapper;

    @Override
    public boolean upsert(AppointmentView view) {
        return written("upsert", view.getId(), () -> repository.upsert(mapper.toEntity(view)));
    }

    @Override
    public boolean markDeleted(UUID id, long version) {
        return written("mark deleted", id, () -> repository.markDeleted(id, version));
    }

    @Override
    public boolean removeTombstoned(UUID id) {
        return written("remove", id, () -> repository.removeTombstoned(id));
    }

    @Override
    public List<DailyCount> dailyCounts(Instant from, Instant toExclusive) {
        try {
            List<DailyCount> counts = repository.dailyCounts(from, toExclusive);
            log.debug("Appointment copies counted: from={}, toExclusive={}", from, toExclusive);
            return counts;
        } catch (AppException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("Appointment copies count failed: from={}, toExclusive={}", from, toExclusive, e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to count the appointment copies", e);
        }
    }

    /** One write, its answer logged and its failure mapped as the class comment says. */
    private boolean written(String write, UUID id, BooleanSupplier statement) {
        try {
            boolean changed = statement.getAsBoolean();
            log.debug("Appointment copy {}: id={}, changed={}", write, id, changed);
            return changed;
        } catch (AppException e) {
            throw e;
        } catch (RuntimeException e) {
            if (e instanceof DataAccessException dataAccess && dataAccess.contains(DataIntegrityViolationException.class)) {
                throw refused(write, id, dataAccess);
            }
            log.error("Appointment copy {} failed: id={}", write, id, e);
            throw new AppException(ErrorCode.DATABASE_ERROR, "Failed to write the appointment copy", e);
        }
    }

    /**
     * A write the database refused by a constraint (accepted: P17): logged by the constraint's name
     * and the id only. The driver's exception is dropped, not wrapped: its message carries the row's
     * values.
     */
    private AppException refused(String write, UUID id, DataAccessException e) {
        log.warn("Appointment copy {} refused: constraint={}, id={}", write, ErrorCodes.constraintName(e), id);
        return new AppException(ErrorCode.CONFLICT);
    }
}
