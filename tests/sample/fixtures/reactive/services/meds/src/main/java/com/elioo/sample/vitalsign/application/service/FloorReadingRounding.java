package com.elioo.sample.vitalsign.application.service;

import java.math.BigDecimal;
import java.math.RoundingMode;

import org.springframework.stereotype.Component;

import com.elioo.sample.vitalsign.application.port.out.ReadingRounding;

/** Rounds down to one decimal: 72.45 is 72.4. The switch's {@code floor} variant (GUIDE §15). */
@Component
public class FloorReadingRounding implements ReadingRounding {

    private static final int DECIMALS = 1;

    @Override
    public BigDecimal round(BigDecimal value) {
        return value.setScale(DECIMALS, RoundingMode.FLOOR);
    }
}
