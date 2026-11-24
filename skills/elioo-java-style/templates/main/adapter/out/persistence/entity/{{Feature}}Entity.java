package {{root}}.{{feature}}.adapter.out.persistence.entity;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import org.springframework.data.annotation.CreatedBy;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.LastModifiedBy;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;

import {{root}}.core.base.OwnedEntity;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * The {{schema}}.{{table}} row (GUIDE §9). Lives only in the persistence adapter.
 *
 * <ul>
 *   <li>The id is the domain's UUIDv7 (decided: D10); the row is new while it has no
 *       {@code createdAt}. {@code isNew()} has no side effect: auditing asks it before the insert.</li>
 *   <li>Audit columns are filled by Spring Data auditing (decided: D11), never by hand.</li>
 *   <li>Every row belongs to a {{owner}}: an {@link OwnedEntity}, read and written only with its
 *       owner (accepted: P21).</li>
 * </ul>
 */
@Table(schema = "{{schema}}", name = "{{table}}")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class {{Feature}}Entity implements OwnedEntity {

    @Id
    private UUID id;

    @Column("{{owner_table}}_id")
    private UUID {{ownerCamel}}Id;

    @Column("type")
    private String type;

    @Column("value")
    private BigDecimal value;          // one field per column

    @CreatedBy
    @Column("created_by")
    private String createdBy;

    @CreatedDate
    @Column("created_at")
    private Instant createdAt;

    @LastModifiedBy
    @Column("updated_by")
    private String updatedBy;

    @LastModifiedDate
    @Column("updated_at")
    private Instant updatedAt;

    @Column("deleted_at")
    private Instant deletedAt;

    @Override
    public boolean isNew() {
        return createdAt == null;
    }
}
