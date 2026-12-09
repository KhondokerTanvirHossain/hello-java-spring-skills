package {{root}}.{{feature}}.adapter.out.persistence;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.reactive.TransactionalOperator;

import {{root}}.{{feature}}.adapter.out.persistence.repository.TenantDataR2dbcRepository;
import {{root}}.{{feature}}.application.port.out.TenantDataPersistencePort;
import {{root}}.core.util.exception.AppException;
import {{root}}.core.util.exception.ErrorCodes;
import {{root}}.core.validation.ErrorCode;

import io.r2dbc.spi.R2dbcException;
import io.r2dbc.spi.R2dbcNonTransientResourceException;
import io.r2dbc.spi.R2dbcTimeoutException;
import io.r2dbc.spi.R2dbcTransientResourceException;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * R2DBC persistence adapter for removing a tenant's rows (P52, R19). The whole removal is one transaction: every table
 * or none. The database is a dependency (R14): a connection that cannot be had becomes
 * {@code AppException(DOWNSTREAM_UNAVAILABLE)}, logged here once as a WARN with no stack; every other failure becomes
 * {@code AppException(DATABASE_ERROR)} with the cause attached, logged here once with the stack. Ids and counts at
 * DEBUG, never rows.
 */
@Component
@Slf4j
public class TenantDataPersistenceAdapter implements TenantDataPersistencePort {

    private final TenantDataR2dbcRepository repository;
    private final TransactionalOperator transaction;

    public TenantDataPersistenceAdapter(TenantDataR2dbcRepository repository,
                                        ReactiveTransactionManager transactionManager) {
        this.repository = repository;
        this.transaction = TransactionalOperator.create(transactionManager);
    }

    @Override
    public Mono<Integer> removeTenantRows(String slug) {
        return transaction.transactional(repository.removeTenantRows(slug))
                .doOnSuccess(rows -> log.debug("Tenant rows deleted: tenant={}, rows={}", slug, rows))
                .onErrorMap(e -> !(e instanceof AppException), this::failed);
    }

    private AppException failed(Throwable e) {
        if (unreachable(e)) {
            log.warn("Analytics database unavailable on tenant removal: error={}", ErrorCodes.of(e));
            return new AppException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "The analytics database is unavailable", e);
        }
        log.error("Tenant removal failed", e);
        return new AppException(ErrorCode.DATABASE_ERROR, "Failed to remove the tenant's data", e);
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
