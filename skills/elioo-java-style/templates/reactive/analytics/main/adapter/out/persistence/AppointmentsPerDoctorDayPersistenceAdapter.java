package {{root}}.{{feature}}.adapter.out.persistence;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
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

import io.r2dbc.spi.R2dbcException;
import io.r2dbc.spi.R2dbcNonTransientResourceException;
import io.r2dbc.spi.R2dbcTimeoutException;
import io.r2dbc.spi.R2dbcTransientResourceException;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * R2DBC persistence adapter for the appointments-per-doctor-day report (P52).
 *
 * <p>Every read and the refresh run in a transaction. The refresh runs at read committed: repeatable read takes its
 * snapshot at the first statement, which is the advisory lock, so a run that waited for another could read raw rows
 * older than that run's commit. A refresh that runs past {@code elioo.analytics.refresh-timeout-seconds} (default 120)
 * is cancelled inside its transaction, which rolls back: the report keeps its last good state. With a scope (tenancy), the repository's first statement sets {@code app.tenant}.
 * The analytics database is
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
    private final Duration refreshTimeout;

    public AppointmentsPerDoctorDayPersistenceAdapter(AppointmentsPerDoctorDayR2dbcRepository repository,
                                                      ReactiveTransactionManager transactionManager,
                                                      @Value("${elioo.analytics.refresh-timeout-seconds:120}") long refreshTimeoutSeconds) {
        this.repository = repository;
        this.refreshTimeout = Duration.ofSeconds(refreshTimeoutSeconds);
        this.readTransaction = TransactionalOperator.create(transactionManager);
        DefaultTransactionDefinition refresh = new DefaultTransactionDefinition();
        refresh.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.refreshTransaction = TransactionalOperator.create(transactionManager, refresh);
    }

    @Override
    public Flux<AppointmentsPerDoctorDay> find(String tenantScope, ReportRange range, UUID doctorId) {
        return readTransaction.transactional(repository.find(tenantScope, range.from(), range.to(), doctorId))
                .doOnComplete(() -> log.debug("Report read: {}, scoped={}", range, tenantScope != null))
                .onErrorMap(e -> !(e instanceof AppException), e -> failed("read", e));
    }

    @Override
    public Mono<Integer> refreshIncrementally(Instant now) {
        return refreshTransaction.transactional(repository.refreshIncrementally(now).timeout(refreshTimeout))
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

    /**
     * No connection or no transaction start, or a connection lost: anywhere along the cause chain. Spring turns most
     * driver errors into {@code DataAccessResourceFailureException}, so the driver's own exception decides: a timeout, or a
     * resource error whose SQLSTATE says the server or connection is gone (no state, class 08 connection exception, 53
     * insufficient resources, 57P operator intervention such as a shutdown). A statement the server ended on a limit
     * ({@code 57014}, the refresh's {@code statement_timeout}) or that a trigger refused is a database error.
     */
    private static boolean unreachable(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof CannotCreateTransactionException || t instanceof R2dbcTimeoutException) {
                return true;
            }
            if (t instanceof R2dbcException driver) {
                return (driver instanceof R2dbcNonTransientResourceException
                        || driver instanceof R2dbcTransientResourceException) && serverOrConnectionGone(driver.getSqlState());
            }
            if (t instanceof DataAccessResourceFailureException && !hasDriverCause(t)) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    private static boolean hasDriverCause(Throwable e) {
        for (Throwable t = e.getCause(); t != null && t.getCause() != t; t = t.getCause()) {
            if (t instanceof R2dbcException) {
                return true;
            }
        }
        return false;
    }

    private static boolean serverOrConnectionGone(String sqlState) {
        return sqlState == null || sqlState.startsWith("08") || sqlState.startsWith("53") || sqlState.startsWith("57P");
    }
}
