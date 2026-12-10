package com.elioo.appointment.appointment.application.service;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.appointment.appointment.application.port.out.AppointmentChangePort;
import com.elioo.appointment.appointment.application.port.out.AppointmentPersistencePort;
import com.elioo.appointment.appointment.domain.Appointment;
import com.elioo.appointment.core.messaging.ChangeType;
import com.elioo.appointment.core.messaging.Republisher;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Republishes {@code appointment.appointment.v1} (GUIDE §16, accepted: P50): a run started with
 * {@code --elioo.messaging.republish=appointment.appointment.v1} writes every live appointment to the
 * outbox as {@code UPDATED} at its current version, for a consumer that lost its copy or a new one.
 *
 * <p>The appointments are read by id, {@value #PAGE_SIZE} at a time, each page read and written to
 * the outbox in its own transaction, so no transaction grows with the table; the next page is asked
 * for only once the last one has committed. The page is read {@code FOR SHARE}
 * ({@link AppointmentPersistencePort#findLivePageAfter}): an appointment an uncommitted change holds
 * is read once that change commits, at its new version, so the key's last event is its newest.
 * A soft-deleted appointment is not written. Logs carry counts only.
 *
 * <p>With tenancy (P51) the runner binds each tenant in turn and every page's transaction is that tenant's (R12: every
 * public method here is {@code @Transactional}). {@link #republishAll} is the one that must not run in a transaction of
 * its own: one around the whole run would take in every page's, and grow with the table, so it suspends any it is
 * called in ({@code NOT_SUPPORTED}) and the pages run in theirs.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AppointmentRepublishService implements Republisher {

    /** Appointments read and written per transaction. */
    public static final int PAGE_SIZE = 500;
    /** Below every UUID in PostgreSQL's order: the first page starts after it. */
    private static final UUID BEFORE_FIRST = new UUID(0, 0);

    private final AppointmentPersistencePort appointmentPersistencePort;
    private final AppointmentChangePort appointmentChangePort;
    private final TransactionTemplate transactionTemplate;

    @Override
    @Transactional(readOnly = true)
    public String topic() {
        return AppointmentChangePort.TOPIC;
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public long republishAll() {
        long count = 0;
        UUID after = BEFORE_FIRST;
        List<Appointment> page;
        do {
            UUID from = after;
            page = Objects.requireNonNull(transactionTemplate.execute(status -> writePage(from)));
            count += page.size();
            after = page.isEmpty() ? after : page.getLast().getId();
        } while (page.size() == PAGE_SIZE);
        return count;
    }

    /** One page, read and written to the outbox in the caller's transaction. */
    private List<Appointment> writePage(UUID after) {
        List<Appointment> page = appointmentPersistencePort.findLivePageAfter(after, PAGE_SIZE);
        page.forEach(appointment -> appointmentChangePort.changed(appointment, ChangeType.UPDATED));
        log.debug("Appointments republished: count={}", page.size());
        return page;
    }
}
