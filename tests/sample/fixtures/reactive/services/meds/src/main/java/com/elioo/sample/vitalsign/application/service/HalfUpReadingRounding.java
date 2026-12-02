package com.elioo.sample.vitalsign.application.service;

import java.math.BigDecimal;
import java.math.RoundingMode;

import org.springframework.stereotype.Component;

import com.elioo.sample.vitalsign.application.port.out.ReadingRounding;

/** Rounds half up to one decimal: 72.45 is 72.5. The switch's default variant, {@code half-up} (GUIDE §15). */
@Component
public class HalfUpReadingRounding implements ReadingRounding {

    private static final int DECIMALS = 1;

    @Override
    public BigDecimal round(BigDecimal value) {
        return value.setScale(DECIMALS, RoundingMode.HALF_UP);
    }
}
