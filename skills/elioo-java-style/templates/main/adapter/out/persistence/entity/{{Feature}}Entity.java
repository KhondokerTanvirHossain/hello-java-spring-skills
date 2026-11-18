package {{root}}.{{feature}}.adapter.out.persistence.entity;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import org.springframework.data.annotation.Id;
import org.springframework.data.domain.Persistable;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;

import {{root}}.core.base.BaseEntity;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * {{Feature}} R2DBC entity (maps {@code {{schema}}.{{table}}}).
 *
 * <p>{@link Persistable} with the UUID minted in {@link #isNew()}; audit and soft-delete columns.
 */
@Table(schema = "{{schema}}", name = "{{table}}")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class {{Feature}}Entity implements BaseEntity, Persistable<String> {

    @Id
    private String id;

    @Column("{{owner_table}}_id")
    private String {{ownerCamel}}Id;

    @Column("type")
    private String type;

    @Column("value")
    private BigDecimal value;          // one field per column

    @Column("created_by")
    private String createdBy;

    @Column("created_at")
    private Instant createdAt;

    @Column("updated_by")
    private String updatedBy;

    @Column("updated_at")
    private Instant updatedAt;

    @Column("deleted_at")
    private Instant deletedAt;

    @Override
    public boolean isNew() {
        // Null id => INSERT: generate the UUID primary key.
        boolean isNull = this.id == null;
        if (isNull) {
            this.id = UUID.randomUUID().toString();
        }
        return isNull;
    }
}
