package com.elioo.sample.vitalsign.application.port.in;

import java.math.BigDecimal;

import com.elioo.sample.vitalsign.application.port.in.dto.response.RoundedReadingResponseDto;

/**
 * Rounds a reading for display (sample fixture, GUIDE §15). Called by the unreleased
 * {@code POST /api/v1/meds/patient/rounded-readings}. Plain return types: each request runs on its
 * own virtual thread.
 */
public interface RoundedReadingUseCase {

    /** The value rounded to one decimal, the way the {@code meds.reading.rounding} switch says. */
    RoundedReadingResponseDto round(BigDecimal value);
}
