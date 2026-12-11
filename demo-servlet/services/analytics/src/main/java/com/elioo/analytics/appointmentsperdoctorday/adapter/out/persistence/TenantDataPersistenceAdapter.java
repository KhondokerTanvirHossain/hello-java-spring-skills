package com.elioo.analytics.appointmentsperdoctorday.adapter.out.persistence;

import org.springframework.stereotype.Component;

import com.elioo.analytics.appointmentsperdoctorday.adapter.out.persistence.repository.TenantDataJdbcRepository;
import com.elioo.analytics.appointmentsperdoctorday.application.port.out.TenantDataPersistencePort;
import com.elioo.analytics.core.util.exception.AppException;
import com.elioo.analytics.core.util.exception.ErrorCodes;
import com.elioo.analytics.core.validation.ErrorCode;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * JDBC persistence adapter for removing a tenant's rows (P52, R19). The repository opens the one transaction: every
 * table or none. The database is a dependency (R14): a connection that cannot be had becomes
 * {@code AppException(DOWNSTREAM_UNAVAILABLE)}, logged here once as a WARN with no stack; every other failure becomes
 * {@code AppException(DATABASE_ERROR)} with the cause attached, logged here once with the stack. Ids and counts at
 * DEBUG, never rows.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class TenantDataPersistenceAdapter implements TenantDataPersistencePort {

    private final TenantDataJdbcRepository repository;

    @Override
    public int removeTenantRows(String slug) {
        try {
            int rows = repository.removeTenantRows(slug);
            log.debug("Tenant rows deleted: tenant={}, rows={}", slug, rows);
            return rows;
        } catch (AppException e) {
            throw e;
        } catch (RuntimeException e) {
            throw failed(e);
        }
    }

    private AppException failed(RuntimeException e) {
        if (DatabaseFailures.unreachable(e)) {
            log.warn("Analytics database unavailable on tenant removal: error={}", ErrorCodes.of(e));
            return new AppException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "The analytics database is unavailable", e);
        }
        log.error("Tenant removal failed", e);
        return new AppException(ErrorCode.DATABASE_ERROR, "Failed to remove the tenant's data", e);
    }
}
