package com.elioo.sample.vitalsign.application.port.in.dto.request;

import java.math.BigDecimal;

import jakarta.validation.constraints.NotNull;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * The request to round a reading for display (GUIDE §6). A record (decided: D5). The reading travels
 * in the body, never in the URL (accepted: P33).
 */
public record RoundReadingRequestDto(

        @Schema(description = "The reading to round.", example = "72.45")
        @NotNull(message = "Value is required")
        BigDecimal value

) {
}
