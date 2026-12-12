package com.elioo.analytics.appointmentsperdoctorday.application.service;

import org.springframework.stereotype.Service;

import com.elioo.analytics.appointmentsperdoctorday.application.port.in.RemoveTenantDataUseCase;
import com.elioo.analytics.appointmentsperdoctorday.application.port.out.TenantDataPersistencePort;
import com.elioo.analytics.core.security.Caller;
import com.elioo.analytics.core.util.exception.AppException;
import com.elioo.analytics.core.util.exception.ErrorCodes;
import com.elioo.analytics.core.validation.ErrorCode;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Implements {@link RemoveTenantDataUseCase} (P52, R19). The tenant must be a slug: the id goes into the transaction's
 * {@code app.tenant}, and a value that is no slug (the all-tenants marker {@code *} among them) never reaches it. Logs
 * follow GUIDE §7: INFO when rows were deleted, DEBUG when there were none (a replay of the topic), the tenant's id and
 * the number of rows, never a row; a failure passes through at DEBUG with {@code ErrorCodes.of(e)}, as the adapter
 * logged it.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RemoveTenantDataService implements RemoveTenantDataUseCase {

    private final TenantDataPersistencePort persistencePort;

    @Override
    public Mono<Integer> remove(String slug) {
        if (slug == null || !Caller.TENANT_SLUG.matcher(slug).matches()) {
            log.warn("Tenant removal refused, the id is no slug");
            return Mono.error(new AppException(ErrorCode.FIELD_INVALID, "A tenant's id is a slug"));
        }
        log.debug("Removing the data of tenant: tenant={}", slug);
        return persistencePort.removeTenantRows(slug)
                .doOnSuccess(rows -> {
                    if (rows != null && rows > 0) {
                        log.info("Tenant data removed: tenant={}, rows={}", slug, rows);
                    } else {
                        log.debug("Tenant data already removed: tenant={}", slug);
                    }
                })
                .doOnError(e -> log.debug("Removing the data of tenant failed: tenant={}, error={}", slug, ErrorCodes.of(e)));
    }
}
