package com.elioo.sample.vitalsign.application.service;

import java.math.BigDecimal;

import org.springframework.stereotype.Service;

import com.elioo.sample.core.util.exception.ErrorCodes;
import com.elioo.sample.vitalsign.application.port.in.RoundedReadingUseCase;
import com.elioo.sample.vitalsign.application.port.in.dto.response.RoundedReadingResponseDto;
import com.elioo.sample.vitalsign.application.port.out.ReadingRounding;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Implements {@link RoundedReadingUseCase} through the {@link ReadingRounding} port. Which variant
 * answers is the switch's business (GUIDE §15): this class never knows a flag exists. The reading
 * is never logged (GUIDE §7).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RoundedReadingService implements RoundedReadingUseCase {

    private final ReadingRounding readingRounding;

    @Override
    public RoundedReadingResponseDto round(BigDecimal value) {
        log.debug("Rounding a reading");
        try {
            RoundedReadingResponseDto rounded = new RoundedReadingResponseDto(readingRounding.round(value));
            log.debug("Reading rounded");
            return rounded;
        } catch (RuntimeException e) {
            log.debug("Rounding a reading failed: error={}", ErrorCodes.of(e));
            throw e;
        }
    }
}
