package {{root}}.{{feature}}.adapter.out.persistence;

import java.time.Instant;
import java.util.UUID;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.springframework.transaction.support.DefaultTransactionDefinition;

import {{root}}.{{feature}}.adapter.out.persistence.repository.AppointmentsPerDoctorDayR2dbcRepository;
import {{root}}.{{feature}}.application.port.out.AppointmentsPerDoctorDayPersistencePort;
import {{root}}.{{feature}}.domain.AppointmentsPerDoctorDay;
import {{root}}.{{feature}}.domain.ReportRange;
import {{root}}.core.util.exception.AppException;
import {{root}}.core.util.exception.ErrorCodes;
import {{root}}.core.validation.ErrorCode;

import io.r2dbc.spi.R2dbcNonTransientResourceException;
import io.r2dbc.spi.R2dbcTimeoutException;
import io.r2dbc.spi.R2dbcTransientResourceException;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * R2DBC persistence adapter for the appointments-per-doctor-day report (P52).
 *
 * <p>Every read and the refresh run in a transaction (the refresh at repeatable read, so its statements see one
 * snapshot of raw); with a scope, the repository's first statement sets {@code app.tenant}. The analytics database is
 * a copy fed from elsewhere, so it behaves as a dependency (R14): a connection that cannot be had, or that is lost,
 * becomes {@code AppException(DOWNSTREAM_UNAVAILABLE)}, logged here once as a WARN with no stack; every other
 * database failure becomes {@code AppException(DATABASE_ERROR)} with the cause attached, logged here, once, with the
 * stack trace. Ids and counts at DEBUG, never rows.
 */
@Component
@Slf4j
public class AppointmentsPerDoctorDayPersistenceAdapter implements AppointmentsPerDoctorDayPersistencePort {

    private final AppointmentsPerDoctorDayR2dbcRepository repository;
    private final TransactionalOperator readTransaction;
    private final TransactionalOperator refreshTransaction;

    public AppointmentsPerDoctorDayPersistenceAdapter(AppointmentsPerDoctorDayR2dbcRepository repository,
                                                      ReactiveTransactionManager transactionManager) {
        this.repository = repository;
        this.readTransaction = TransactionalOperator.create(transactionManager);
        DefaultTransactionDefinition snapshot = new DefaultTransactionDefinition();
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.refreshTransaction = TransactionalOperator.create(transactionManager, snapshot);
    }

    @Override
    public Flux<AppointmentsPerDoctorDay> find(String tenantScope, ReportRange range, UUID doctorId) {
        return readTransaction.transactional(repository.find(tenantScope, range.from(), range.to(), doctorId))
                .doOnComplete(() -> log.debug("Report read: {}, scoped={}", range, tenantScope != null))
                .onErrorMap(e -> !(e instanceof AppException), e -> failed("read", e));
    }

    @Override
    public Mono<Integer> refreshIncrementally(Instant now) {
        return refreshTransaction.transactional(repository.refreshIncrementally(now))
                .doOnSuccess(changed -> log.debug("Report refresh persisted: rows={}", changed))
                .onErrorMap(e -> !(e instanceof AppException), e -> failed("refresh", e));
    }

    /** What a database failure becomes: a dependency that is away, or a database error. */
    private AppException failed(String what, Throwable e) {
        if (unreachable(e)) {
            log.warn("Analytics database unavailable on {}: error={}", what, ErrorCodes.of(e));
            return new AppException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "The analytics database is unavailable", e);
        }
        log.error("Report {} failed", what, e);
        return new AppException(ErrorCode.DATABASE_ERROR, "Failed to " + what + " the report", e);
    }

    /** No connection or no transaction start, or a connection lost: anywhere along the cause chain. */
    private static boolean unreachable(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof DataAccessResourceFailureException || t instanceof CannotCreateTransactionException
                    || t instanceof R2dbcTimeoutException || t instanceof R2dbcNonTransientResourceException
                    || t instanceof R2dbcTransientResourceException) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }
}
