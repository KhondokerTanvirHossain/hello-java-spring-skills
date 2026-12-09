package {{root}}.{{feature}}.adapter.out.persistence.entity;

import java.util.UUID;

import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;

/**
 * The ref.{{ref_table}} row (GUIDE §9, §10, P51): reference data shared by every tenant, the one kind of entity that names
 * its schema ({@code ref}). A record and never a {@code BaseEntity}: it has no audit columns, no soft delete and is
 * never saved, because only an import job ({@code ref_writer}) writes {@code ref}. It is read through a plain Spring
 * Data {@code Repository}, never a {@code GenericRepository} (ArchUnit {@code ref_entities_are_read_only}).
 */
@Table(schema = "ref", name = "{{ref_table}}")
public record {{Ref}}Entity(@Id UUID id, String code, String label) {
}
