package com.elioo.sample.vitalsign.application.port.in.dto.response;

import java.math.BigDecimal;

import io.swagger.v3.oas.annotations.media.Schema;

/** A reading rounded for display (GUIDE §6). A record (decided: D5). */
@Schema(description = "A reading rounded for display.")
public record RoundedReadingResponseDto(
        @Schema(description = "The value rounded to one decimal", example = "72.5") BigDecimal value) {
}
