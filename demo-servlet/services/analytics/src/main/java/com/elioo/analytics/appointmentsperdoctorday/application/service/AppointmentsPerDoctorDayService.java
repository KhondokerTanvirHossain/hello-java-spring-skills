package com.elioo.analytics.appointmentsperdoctorday.application.service;

import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.elioo.analytics.appointmentsperdoctorday.application.port.in.AppointmentsPerDoctorDayUseCase;
import com.elioo.analytics.appointmentsperdoctorday.application.port.in.dto.response.AppointmentsPerDoctorDayResponseDto;
import com.elioo.analytics.appointmentsperdoctorday.application.port.out.AppointmentsPerDoctorDayPersistencePort;
import com.elioo.analytics.appointmentsperdoctorday.domain.AppointmentsPerDoctorDay;
import com.elioo.analytics.appointmentsperdoctorday.domain.ReportRange;
import com.elioo.analytics.core.security.Caller;
import com.elioo.analytics.core.util.exception.AppException;
import com.elioo.analytics.core.util.exception.ErrorCodes;
import com.elioo.analytics.core.validation.ErrorCode;

import lombok.extern.slf4j.Slf4j;

/**
 * Implements {@link AppointmentsPerDoctorDayUseCase}: it decides whose rows a caller may read (P52, R11) and hands
 * that scope to the port; the row-level security does the bounding, the service only names the scope.
 *
 * <ul>
 *   <li>Without tenancy ({@code elioo.tenancy.enabled}, default false) there is one report and the scope is
 *       {@code null}.</li>
 *   <li>With tenancy a viewer's scope is its token's tenant, and a viewer without one is refused. An admin's scope is
 *       the tenant it names, or {@value #ALL_TENANTS}, the all-tenants marker, when it names none. A tenant it names
 *       must be a slug: {@value #ALL_TENANTS} is never one, so a caller cannot pass the marker as a tenant. The admin
 *       route is a platform route: an admin whose token carries a tenant is refused, whatever it asks for.</li>
 * </ul>
 *
 * <p>Rows come back ordered by day, then doctor, then tenant. Logs follow GUIDE §7: DEBUG entry and pass-through,
 * WARN where a request is refused; ids and counts only, never a row.
 */
@Service
@Slf4j
public class AppointmentsPerDoctorDayService implements AppointmentsPerDoctorDayUseCase {

    /** The scope that reads every tenant: set only by the admin route (R11). */
    static final String ALL_TENANTS = "*";

    /** UUID text sorts as Postgres sorts the uuid type; {@link UUID#compareTo} compares signed. */
    private static final Comparator<AppointmentsPerDoctorDay> ORDER = Comparator
            .comparing(AppointmentsPerDoctorDay::day)
            .thenComparing(row -> row.doctorId().toString())
            .thenComparing(AppointmentsPerDoctorDay::tenantId, Comparator.nullsFirst(Comparator.naturalOrder()));

    private final AppointmentsPerDoctorDayPersistencePort persistencePort;
    private final boolean tenancy;

    public AppointmentsPerDoctorDayService(AppointmentsPerDoctorDayPersistencePort persistencePort,
                                           @Value("${elioo.tenancy.enabled:false}") boolean tenancy) {
        this.persistencePort = persistencePort;
        this.tenancy = tenancy;
    }

    @Override
    public List<AppointmentsPerDoctorDayResponseDto> forViewer(Caller caller, ReportRange range, UUID doctorId) {
        log.debug("Reading the report as a viewer: {}", range);
        String scope;
        if (!tenancy) {
            scope = null;
        } else if (caller.hasTenant()) {
            scope = caller.tenantId();
        } else {
            log.warn("Viewer has no tenant: userId={}", caller.userId());
            throw new AppException(ErrorCode.AUTH_FORBIDDEN);
        }
        return read(scope, range, doctorId, false);
    }

    @Override
    public List<AppointmentsPerDoctorDayResponseDto> forAdmin(Caller caller, ReportRange range, UUID doctorId,
                                                              String tenantId) {
        log.debug("Reading the report as an admin: {}", range);
        String scope = null;
        if (tenancy) {
            if (caller.hasTenant()) {
                log.warn("Admin route refused for a caller with a tenant: userId={}, tenantId={}", caller.userId(),
                        caller.tenantId());
                throw new AppException(ErrorCode.AUTH_FORBIDDEN);
            }
            if (tenantId != null && !Caller.TENANT_SLUG.matcher(tenantId).matches()) {
                log.warn("Admin asked for a tenant that is no slug: userId={}", caller.userId());
                throw new AppException(ErrorCode.FIELD_INVALID, "tenantId is a tenant's slug");
            }
            scope = tenantId == null ? ALL_TENANTS : tenantId;
        }
        return read(scope, range, doctorId, true);
    }

    private List<AppointmentsPerDoctorDayResponseDto> read(String scope, ReportRange range, UUID doctorId,
                                                           boolean showTenant) {
        try {
            List<AppointmentsPerDoctorDayResponseDto> rows = persistencePort.find(scope, range, doctorId).stream()
                    .sorted(ORDER)
                    .map(row -> new AppointmentsPerDoctorDayResponseDto(row.day(), row.doctorId(), row.appointments(),
                            showTenant ? row.tenantId() : null))
                    .toList();
            log.debug("Read the report: rows={}", rows.size());
            return rows;
        } catch (RuntimeException e) {
            log.debug("Reading the report failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }
}
