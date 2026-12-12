package com.elioo.sample.vitalsign.adapter.in.controller;

import jakarta.validation.Valid;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.elioo.sample.core.flags.Unreleased;
import com.elioo.sample.core.response.ApiResponse;
import com.elioo.sample.core.util.exception.ErrorCodes;
import com.elioo.sample.vitalsign.application.port.in.RoundedReadingUseCase;
import com.elioo.sample.vitalsign.application.port.in.dto.request.RoundReadingRequestDto;
import com.elioo.sample.vitalsign.application.port.in.dto.response.RoundedReadingResponseDto;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Sample fixture (GUIDE §15): an unreleased endpoint. Until its flag
 * {@code route.POST./api/v1/meds/patient/rounded-readings} exists and is on, it answers exactly like
 * a route that does not exist (404 {@code HTTP_404}).
 *
 * <ul>
 *   <li>POST /api/v1/meds/patient/rounded-readings - a reading rounded for display; the reading is in
 *       the body, never in the URL (P33)</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/meds/patient/rounded-readings")
@Tag(name = "RoundedReading", description = "Readings rounded for display")
@RequiredArgsConstructor
@Slf4j
public class RoundedReadingController {

    private final RoundedReadingUseCase useCase;

    @Operation(
        summary = "Round a reading for display",
        description = "Unreleased: 404 HTTP_404 until its flag is on. The rounding follows the meds.reading.rounding switch."
    )
    @Unreleased
    @PostMapping
    public ResponseEntity<ApiResponse<RoundedReadingResponseDto>> round(
            @Valid @RequestBody RoundReadingRequestDto request) {
        log.debug("POST /patient/rounded-readings");
        try {
            ResponseEntity<ApiResponse<RoundedReadingResponseDto>> response =
                ResponseEntity.ok(ApiResponse.ok(useCase.round(request.value()), "Reading rounded successfully"));
            log.debug("POST /patient/rounded-readings done: status={}", response.getStatusCode());
            return response;
        } catch (RuntimeException e) {
            log.debug("POST /patient/rounded-readings failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }
}
