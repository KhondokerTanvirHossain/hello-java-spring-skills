package com.elioo.sample.vitalsign.adapter.in.controller;

import java.math.BigDecimal;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.elioo.sample.core.flags.Unreleased;
import com.elioo.sample.core.response.ApiResponse;
import com.elioo.sample.core.util.exception.ErrorCodes;
import com.elioo.sample.vitalsign.application.port.in.RoundedReadingUseCase;
import com.elioo.sample.vitalsign.application.port.in.dto.response.RoundedReadingResponseDto;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Sample fixture (GUIDE §15): an unreleased endpoint. Until its flag
 * {@code route.GET./api/v1/meds/patient/rounded-readings} exists and is on, it answers exactly like
 * a route that does not exist (404 {@code HTTP_404}).
 *
 * <ul>
 *   <li>GET /api/v1/meds/patient/rounded-readings?value= - a reading rounded for display</li>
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
    @GetMapping
    public Mono<ResponseEntity<ApiResponse<RoundedReadingResponseDto>>> round(@RequestParam("value") BigDecimal value) {
        log.debug("GET /patient/rounded-readings");
        return useCase.round(value)
                .map(rounded -> ResponseEntity.ok(ApiResponse.ok(rounded, "Reading rounded successfully")))
                .doOnSuccess(response -> log.debug("GET /patient/rounded-readings done: status={}",
                        response.getStatusCode()))
                .doOnError(e -> log.debug("GET /patient/rounded-readings failed: error={}", ErrorCodes.of(e)));
    }
}
