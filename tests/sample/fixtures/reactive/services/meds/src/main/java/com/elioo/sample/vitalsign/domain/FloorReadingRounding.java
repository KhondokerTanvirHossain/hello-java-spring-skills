package com.elioo.sample.vitalsign.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Rounds down: with one decimal, 72.45 is 72.4. The switch's {@code floor} variant (GUIDE §15). */
public final class FloorReadingRounding implements ReadingRounding {

    private final int decimals;

    /** Rounds to {@code decimals} places. */
    public FloorReadingRounding(int decimals) {
        this.decimals = decimals;
    }

    @Override
    public BigDecimal round(BigDecimal value) {
        return value.setScale(decimals, RoundingMode.FLOOR);
    }
}
