package com.elioo.sample.vitalsign.application.port.out;

import java.math.BigDecimal;

/**
 * How a reading is rounded for display (sample fixture, GUIDE §15). Two variants implement it,
 * {@code HalfUpReadingRounding} and {@code FloorReadingRounding}; the slice's switch bean picks one
 * per call by the flag {@code meds.reading.rounding}. The service injects this port and never knows
 * a flag exists.
 */
public interface ReadingRounding {

    /** The value rounded to one decimal. */
    BigDecimal round(BigDecimal value);
}
