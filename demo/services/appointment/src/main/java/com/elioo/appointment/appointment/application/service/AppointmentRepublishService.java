package com.elioo.appointment.appointment.application.service;

import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.reactive.TransactionalOperator;

import com.elioo.appointment.appointment.application.port.out.AppointmentChangePort;
import com.elioo.appointment.appointment.application.port.out.AppointmentPersistencePort;
import com.elioo.appointment.appointment.domain.Appointment;
import com.elioo.appointment.core.messaging.ChangeType;
import com.elioo.appointment.core.messaging.Republisher;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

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
 * <p>With tenancy (P51) the runner binds each tenant in turn around {@link #republishAll()}, and every page's
 * transaction is that tenant's. Neither method is {@code @Transactional}, the one exception to R12's rule
 * ({@code TenancyArchitectureTest}): {@link #topic()} has no reactive type to run a transaction on, and one around the
 * whole run would take in every page's.
 */
@Service
@Slf4j
public class AppointmentRepublishService implements Republisher {

    /** Appointments read and written per transaction. */
    public static final int PAGE_SIZE = 500;
    /** Below every UUID in PostgreSQL's order: the first page starts after it. */
    private static final UUID BEFORE_FIRST = new UUID(0, 0);

    private final AppointmentPersistencePort appointmentPersistencePort;
    private final AppointmentChangePort appointmentChangePort;
    private final TransactionalOperator transactionalOperator;

    public AppointmentRepublishService(AppointmentPersistencePort appointmentPersistencePort,
                                       AppointmentChangePort appointmentChangePort,
                                       TransactionalOperator transactionalOperator) {
        this.appointmentPersistencePort = appointmentPersistencePort;
        this.appointmentChangePort = appointmentChangePort;
        this.transactionalOperator = transactionalOperator;
    }

    @Override
    public String topic() {
        return AppointmentChangePort.TOPIC;
    }

    @Override
    public Mono<Long> republishAll() {
        return writePage(BEFORE_FIRST)
                .expand(page -> page.size() < PAGE_SIZE ? Mono.empty() : writePage(page.getLast().getId()))
                .reduce(0L, (count, page) -> count + page.size());
    }

    /**
     * One page, read and written to the outbox in one transaction. The page is read to its end before
     * the first event is written: both run on the transaction's one connection, which takes a new
     * statement only once the last one's rows are all read, so writing while the read still streams
     * would wait on itself.
     */
    private Mono<List<Appointment>> writePage(UUID after) {
        return appointmentPersistencePort.findLivePageAfter(after, PAGE_SIZE)
                .collectList()
                .flatMap(page -> Flux.fromIterable(page)
                        .concatMap(appointment -> appointmentChangePort.changed(appointment, ChangeType.UPDATED))
                        .then(Mono.just(page)))
                .as(transactionalOperator::transactional)
                .doOnSuccess(page -> log.debug("Appointments republished: count={}", page.size()));
    }
}
