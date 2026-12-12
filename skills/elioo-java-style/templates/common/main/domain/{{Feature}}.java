package {{root}}.{{feature}}.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

import {{root}}.core.base.BaseDomain;
import {{root}}.core.util.Ids;
import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;

import lombok.Getter;

/**
 * One {{featureCamel}} record (GUIDE §5). Always valid (decided: D5, D6):
 *
 * <ul>
 *   <li>{@link #create} applies the rule and refuses what it does not allow; {@link #restore}
 *       rebuilds a stored row, which passed the same rule (and the table's CHECK) when written.</li>
 *   <li>No setters and no public constructor: once built, nothing can make it invalid.</li>
 *   <li>{@code toString()} prints the id only: the values may be personal health data.</li>
 * </ul>
 */
@Getter
public final class {{Feature}} implements BaseDomain {

    /** The decimals the value's column keeps: {@code numeric(10, 2)}. */
    private static final int VALUE_SCALE = 2;

    private final UUID id;
    private final UUID {{ownerCamel}}Id;
    private final {{Feature}}Type type;
    private final BigDecimal value;          // one field per column: replace with the slice's fields
    private final String createdBy;
    private final Instant createdAt;
    private final String updatedBy;
    private final Instant updatedAt;
    private final Instant deletedAt;

    private {{Feature}}(UUID id, UUID {{ownerCamel}}Id, {{Feature}}Type type, BigDecimal value,
                        String createdBy, Instant createdAt, String updatedBy, Instant updatedAt, Instant deletedAt) {
        this.id = id;
        this.{{ownerCamel}}Id = {{ownerCamel}}Id;
        this.type = type;
        this.value = value;
        this.createdBy = createdBy;
        this.createdAt = createdAt;
        this.updatedBy = updatedBy;
        this.updatedAt = updatedAt;
        this.deletedAt = deletedAt;
    }

    /** A new record for its {{owner}}, with its UUIDv7 id; refuses a value the rule does not allow. */
    public static {{Feature}} create(UUID {{ownerCamel}}Id, {{Feature}}Type type, BigDecimal value) {
        Objects.requireNonNull({{ownerCamel}}Id, "{{ownerCamel}}Id");
        Objects.requireNonNull(type, "type");
        if (!isAllowed(type, value)) {
            throw new AppException(ErrorCode.{{FEATURE}}_VALUE_INVALID);
        }
        return new {{Feature}}(Ids.newId(), {{ownerCamel}}Id, type, value, null, null, null, null, null);
    }

    /** A stored row, rebuilt by the persistence adapter. */
    public static {{Feature}} restore(UUID id, UUID {{ownerCamel}}Id, {{Feature}}Type type, BigDecimal value,
                                      String createdBy, Instant createdAt, String updatedBy, Instant updatedAt,
                                      Instant deletedAt) {
        return new {{Feature}}(id, {{ownerCamel}}Id, type, value, createdBy, createdAt, updatedBy, updatedAt, deletedAt);
    }

    /**
     * The rule (FILL: the slice's own): positive, at most the type's maximum, and no more decimals than the
     * column keeps ({@code numeric(10, 2)}: {@link #VALUE_SCALE}). The table's CHECK mirrors the sign; the
     * scale is here because the column would round a third decimal away, not refuse it.
     */
    private static boolean isAllowed({{Feature}}Type type, BigDecimal value) {
        return value != null
                && value.signum() > 0
                && value.stripTrailingZeros().scale() <= VALUE_SCALE
                && value.compareTo(type.maxValue()) <= 0;
    }

    @Override
    public String toString() {
        return "{{Feature}}[id=" + id + "]";
    }
}
