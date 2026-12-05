package {{root}}.{{feature}}.adapter.out.persistence.entity;

import java.util.UUID;

import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * The {{schema}}.{{source_table}}_view row (GUIDE §9, §16, accepted: P50): a copy of the owner's
 * {{Source}}, not a {@code BaseEntity}. Its id is the owner's, it has no audit columns, and it is
 * written only by the listener's version-conditional statements ({@code ViewSql}), never saved.
 * {@code deleted} marks a {@code DELETED} event until its tombstone removes the row; the data
 * columns are then null.
 */
@Table(schema = "{{schema}}", name = "{{source_table}}_view")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class {{Source}}ViewEntity {

    @Id
    private UUID id;

    @Column("{{owner_table}}_id")
    private UUID {{ownerCamel}}Id;

    @Column("type")
    private String type;               // one field per column the copy keeps

    @Column("source_version")
    private Long sourceVersion;

    @Column("deleted")
    private boolean deleted;
}
