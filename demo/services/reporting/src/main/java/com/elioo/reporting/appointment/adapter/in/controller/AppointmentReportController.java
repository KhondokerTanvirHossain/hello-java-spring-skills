package com.elioo.reporting.appointment.adapter.in.controller;

import java.time.LocalDate;
import java.util.List;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.elioo.reporting.appointment.application.port.in.AppointmentReportUseCase;
import com.elioo.reporting.appointment.application.port.in.dto.response.DailyCountResponseDto;
import com.elioo.reporting.core.response.ApiResponse;
import com.elioo.reporting.core.util.exception.ErrorCodes;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Appointment reports for admins, read from this service's copy of {@code appointment.appointment.v1}.
 *
 * <ul>
 *   <li>GET /api/v1/reporting/admin/appointments/daily-counts?from=&amp;to= - live appointments per
 *       doctor per UTC day</li>
 * </ul>
 *
 * <p>The {@code admin} role segment makes it admin only (GUIDE §6, accepted: P20). HTTP binding only.
 */
@RestController
@RequestMapping("/api/v1/reporting/admin/appointments")
@Tag(name = "Appointment reports", description = "Counts read from this service's copy of the appointments")
@RequiredArgsConstructor
@Slf4j
public class AppointmentReportController {

    private final AppointmentReportUseCase useCase;

    @Operation(summary = "Count the live appointments per doctor per day",
        description = "REQUESTED and CONFIRMED appointments, per doctor and UTC day of their start, from..to "
            + "inclusive (ISO dates, at most 31 days), ordered by day, then doctor. 400 FIELD_INVALID for to "
            + "before from or a longer range. Read from a copy: an appointment changed a moment ago may not show yet.")
    @GetMapping("/daily-counts")
    public Mono<ResponseEntity<ApiResponse<List<DailyCountResponseDto>>>> dailyCounts(
            @RequestParam("from") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam("to") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        log.debug("GET /admin/appointments/daily-counts from={}, to={}", from, to);
        return useCase.dailyCounts(from, to)
            .map(counts -> ResponseEntity.ok(ApiResponse.ok(counts, "Appointment counts retrieved successfully")))
            .doOnSuccess(response -> log.debug("GET /admin/appointments/daily-counts done: status={}",
                response.getStatusCode()))
            .doOnError(e -> log.debug("GET /admin/appointments/daily-counts failed: error={}", ErrorCodes.of(e)));
    }
}
