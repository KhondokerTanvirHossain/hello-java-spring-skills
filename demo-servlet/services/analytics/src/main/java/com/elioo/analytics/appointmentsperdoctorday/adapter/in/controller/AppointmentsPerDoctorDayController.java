package com.elioo.analytics.appointmentsperdoctorday.adapter.in.controller;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.elioo.analytics.appointmentsperdoctorday.application.port.in.AppointmentsPerDoctorDayUseCase;
import com.elioo.analytics.appointmentsperdoctorday.application.port.in.dto.response.AppointmentsPerDoctorDayResponseDto;
import com.elioo.analytics.appointmentsperdoctorday.domain.ReportRange;
import com.elioo.analytics.core.response.ApiResponse;
import com.elioo.analytics.core.response.PaginationMeta;
import com.elioo.analytics.core.security.Caller;
import com.elioo.analytics.core.util.exception.ErrorCodes;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * The appointments-per-doctor-day report (P52): how many appointments each doctor has on each UTC day.
 *
 * <ul>
 *   <li>GET /api/v1/analytics/analytics-viewer/appointments-per-doctor-day?from&amp;to&amp;doctorId - the viewer's own report</li>
 *   <li>GET /api/v1/analytics/analytics-admin/appointments-per-doctor-day?from&amp;to&amp;doctorId&amp;tenantId - any tenant's</li>
 * </ul>
 *
 * <p>The {@link Caller} is the verified token's subject, roles and tenant (GUIDE §6, decided: D4), never a value from
 * the path or a parameter; the role segment of the path decides who may call (accepted: P20). {@code from} and
 * {@code to} are ISO dates, both included, at most 366 days apart ({@link ReportRange}). HTTP binding only: no
 * business rule lives in this class.
 */
@RestController
@RequestMapping("/api/v1/analytics")
@Tag(name = "Appointments per doctor and day", description = "How many appointments each doctor has on each UTC day")
@RequiredArgsConstructor
@Slf4j
public class AppointmentsPerDoctorDayController {

    private final AppointmentsPerDoctorDayUseCase useCase;

    @Operation(
        summary = "The viewer's appointments per doctor and day",
        description = "Rows ordered by day, then doctor. With tenancy, the caller's own tenant. FIELD_INVALID for a from"
            + " after the to or a range over 366 days; AUTH_FORBIDDEN for a caller with no tenant; DOWNSTREAM_UNAVAILABLE"
            + " while the analytics database is down. Always enveloped with meta.pagination."
    )
    @GetMapping("/analytics-viewer/appointments-per-doctor-day")
    public ResponseEntity<ApiResponse<List<AppointmentsPerDoctorDayResponseDto>>> forViewer(
            @Parameter(hidden = true) Caller caller,
            @RequestParam("from") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam("to") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(value = "doctorId", required = false) UUID doctorId) {

        log.debug("GET /analytics-viewer/appointments-per-doctor-day");

        try {
            ReportRange range = ReportRange.of(from, to);
            ResponseEntity<ApiResponse<List<AppointmentsPerDoctorDayResponseDto>>> response =
                envelope(useCase.forViewer(caller, range, doctorId));
            log.debug("GET /analytics-viewer/appointments-per-doctor-day done: status={}", response.getStatusCode());
            return response;
        } catch (RuntimeException e) {
            log.debug("GET /analytics-viewer/appointments-per-doctor-day failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    @Operation(
        summary = "The admin's appointments per doctor and day",
        description = "Rows ordered by day, then doctor. With tenancy, one tenant (tenantId) or all of them, and each row"
            + " names its tenant. Without tenancy tenantId is ignored. FIELD_INVALID for a from after the to, a range"
            + " over 366 days or a tenantId that is no slug; DOWNSTREAM_UNAVAILABLE while the analytics database is down."
    )
    @GetMapping("/analytics-admin/appointments-per-doctor-day")
    public ResponseEntity<ApiResponse<List<AppointmentsPerDoctorDayResponseDto>>> forAdmin(
            @Parameter(hidden = true) Caller caller,
            @RequestParam("from") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam("to") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(value = "doctorId", required = false) UUID doctorId,
            @RequestParam(value = "tenantId", required = false) String tenantId) {

        log.debug("GET /analytics-admin/appointments-per-doctor-day");

        try {
            ReportRange range = ReportRange.of(from, to);
            ResponseEntity<ApiResponse<List<AppointmentsPerDoctorDayResponseDto>>> response =
                envelope(useCase.forAdmin(caller, range, doctorId, tenantId));
            log.debug("GET /analytics-admin/appointments-per-doctor-day done: status={}", response.getStatusCode());
            return response;
        } catch (RuntimeException e) {
            log.debug("GET /analytics-admin/appointments-per-doctor-day failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }

    private static ResponseEntity<ApiResponse<List<AppointmentsPerDoctorDayResponseDto>>> envelope(
            List<AppointmentsPerDoctorDayResponseDto> rows) {
        return ResponseEntity.ok(ApiResponse.ok(rows, "Appointments per doctor and day retrieved successfully",
            PaginationMeta.single(rows.size())));
    }
}
