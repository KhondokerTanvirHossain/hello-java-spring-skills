package com.elioo.analytics.appointmentsperdoctorday.adapter.out.persistence;

import org.springframework.stereotype.Component;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.reactive.TransactionalOperator;

import com.elioo.analytics.appointmentsperdoctorday.adapter.out.persistence.repository.TenantDataR2dbcRepository;
import com.elioo.analytics.appointmentsperdoctorday.application.port.out.TenantDataPersistencePort;
import com.elioo.analytics.core.util.exception.AppException;
import com.elioo.analytics.core.util.exception.ErrorCodes;
import com.elioo.analytics.core.validation.ErrorCode;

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
        if (DatabaseFailures.unreachable(e)) {
            log.warn("Analytics database unavailable on tenant removal: error={}", ErrorCodes.of(e));
            return new AppException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "The analytics database is unavailable", e);
        }
        log.error("Tenant removal failed", e);
        return new AppException(ErrorCode.DATABASE_ERROR, "Failed to remove the tenant's data", e);
    }
}
