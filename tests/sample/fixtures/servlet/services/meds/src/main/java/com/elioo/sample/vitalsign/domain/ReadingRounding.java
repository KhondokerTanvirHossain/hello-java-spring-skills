package com.elioo.sample.vitalsign.domain;

import java.math.BigDecimal;

/**
 * How a reading is rounded for display: a domain policy (sample fixture, GUIDE §15). Two variants
 * implement it, {@link HalfUpReadingRounding} and {@link FloorReadingRounding}, plain Java in the
 * domain; the slice's switch config builds them and picks one per call by the flag
 * {@code meds.reading.rounding}. The service injects this interface and never knows a flag exists.
 */
public interface ReadingRounding {

    /** The value rounded to this policy's decimals. */
    BigDecimal round(BigDecimal value);
}
