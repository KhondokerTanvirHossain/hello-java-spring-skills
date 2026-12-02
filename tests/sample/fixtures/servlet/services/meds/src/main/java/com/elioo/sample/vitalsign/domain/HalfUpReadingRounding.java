package com.elioo.sample.vitalsign.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Rounds half up: with one decimal, 72.45 is 72.5. The switch's default variant, {@code half-up} (GUIDE §15). */
public final class HalfUpReadingRounding implements ReadingRounding {

    private final int decimals;

    /** Rounds to {@code decimals} places. */
    public HalfUpReadingRounding(int decimals) {
        this.decimals = decimals;
    }

    @Override
    public BigDecimal round(BigDecimal value) {
        return value.setScale(decimals, RoundingMode.HALF_UP);
    }
}
