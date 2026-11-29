package com.elioo.appointment.doctor.adapter.in.controller;

import java.util.List;
import java.util.UUID;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.elioo.appointment.core.response.ApiResponse;
import com.elioo.appointment.core.response.PaginationMeta;
import com.elioo.appointment.core.util.exception.ErrorCodes;
import com.elioo.appointment.doctor.application.port.in.DoctorUseCase;
import com.elioo.appointment.doctor.application.port.in.dto.response.DoctorSummaryDto;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * The doctor directory, for patients choosing whom to book.
 *
 * <ul>
 *   <li>GET /api/v1/appointment/patient/doctors?specialty=&amp;page=&amp;size= - one page of live doctors</li>
 *   <li>GET /api/v1/appointment/patient/doctors/{id} - one doctor</li>
 * </ul>
 *
 * <p>Under the {@code patient} role segment: the caller is a patient (GUIDE §6, accepted: P20).
 */
@RestController
@RequestMapping("/api/v1/appointment/patient/doctors")
@Tag(name = "Doctor directory", description = "Live doctors a patient can book")
@RequiredArgsConstructor
@Slf4j
public class DoctorDirectoryController {

    private final DoctorUseCase useCase;

    @Operation(summary = "List doctors",
        description = "Live doctors ordered by name, one page at a time (size 1 to 100); specialty narrows the list.")
    @GetMapping
    public Mono<ResponseEntity<ApiResponse<List<DoctorSummaryDto>>>> list(
            @RequestParam(value = "specialty", required = false) String specialty,
            @RequestParam(value = "page", defaultValue = "0") @Min(0) int page,
            @RequestParam(value = "size", defaultValue = "20") @Min(1) @Max(100) int size) {
        log.debug("GET /patient/doctors page={}, size={}", page, size);
        return useCase.listDirectory(specialty, page, size)
            .map(found -> ResponseEntity.ok(ApiResponse.ok(found.items(), "Doctors retrieved successfully",
                PaginationMeta.of(page, size, found.totalElements()))))
            .doOnSuccess(response -> log.debug("GET /patient/doctors done: status={}", response.getStatusCode()))
            .doOnError(e -> log.debug("GET /patient/doctors failed: error={}", ErrorCodes.of(e)));
    }

    @Operation(summary = "Read one doctor", description = "404 DOCTOR_NOT_FOUND for an unknown or deleted doctor.")
    @GetMapping("/{id}")
    public Mono<ResponseEntity<ApiResponse<DoctorSummaryDto>>> get(@PathVariable("id") UUID id) {
        log.debug("GET /patient/doctors/{id} id={}", id);
        return useCase.getFromDirectory(id)
            .map(found -> ResponseEntity.ok(ApiResponse.ok(found, "Doctor retrieved successfully")))
            .doOnSuccess(response -> log.debug("GET /patient/doctors/{id} done: status={}", response.getStatusCode()))
            .doOnError(e -> log.debug("GET /patient/doctors/{id} failed: error={}", ErrorCodes.of(e)));
    }
}
