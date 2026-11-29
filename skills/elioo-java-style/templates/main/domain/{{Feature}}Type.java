package {{root}}.{{feature}}.domain;

import java.math.BigDecimal;

/**
 * Kinds of {{Feature}}, each carrying its own data, so no switch statement spreads around the slice.
 */
public enum {{Feature}}Type {

    EXAMPLE("unit", new BigDecimal("1000"));   // FILL: the real kinds

    private final String unit;
    private final BigDecimal maxValue;

    {{Feature}}Type(String unit, BigDecimal maxValue) {
        this.unit = unit;
        this.maxValue = maxValue;
    }

    public String unit() {
        return unit;
    }

    public BigDecimal maxValue() {
        return maxValue;
    }
}
