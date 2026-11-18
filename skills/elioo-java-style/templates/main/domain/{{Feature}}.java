package {{root}}.{{feature}}.domain;

import java.math.BigDecimal;
import java.time.Instant;

import {{root}}.core.base.BaseDomain;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * FILL: one sentence on what one {{Feature}} is.
 *
 * <p>Framework-free: no Spring, Jakarta, R2DBC or ModelMapper type (ArchitectureTest).
 * Business rules live here as methods.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class {{Feature}} implements BaseDomain {

    private String id;
    private String {{ownerCamel}}Id;
    private {{Feature}}Type type;
    private BigDecimal value;          // one field per column: replace with the slice's fields
    private String createdBy;
    private Instant createdAt;
    private String updatedBy;
    private Instant updatedAt;
    private Instant deletedAt;

    /**
     * FILL: the business rule, stated in one line. Mirrored by a CHECK constraint in the changeset.
     */
    public boolean hasValidValue() {
        return value != null
                && value.signum() > 0
                && value.compareTo(type.maxValue()) <= 0;
    }
}
