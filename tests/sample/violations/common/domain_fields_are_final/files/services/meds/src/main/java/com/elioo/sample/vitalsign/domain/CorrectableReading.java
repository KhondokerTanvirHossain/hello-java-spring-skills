package com.elioo.sample.vitalsign.domain;

import java.math.BigDecimal;
import java.util.Objects;

/** Violation: a domain field that is not final can be changed after the rule ran (accepted: P22). */
public final class CorrectableReading {

    private BigDecimal value;

    private CorrectableReading(BigDecimal value) {
        this.value = value;
    }

    public static CorrectableReading of(BigDecimal value) {
        return new CorrectableReading(Objects.requireNonNull(value, "value"));
    }

    public BigDecimal value() {
        return value;
    }

    void correct(BigDecimal corrected) {
        this.value = corrected;
    }
}
