package {{root}}.{{feature}}.adapter.out.persistence.mapper;

import java.util.UUID;

import org.mapstruct.Mapper;

import {{root}}.{{feature}}.adapter.out.persistence.entity.{{Feature}}Entity;
import {{root}}.{{feature}}.domain.{{Feature}};
import {{root}}.{{feature}}.domain.{{Feature}}Type;

/**
 * Domain ↔ entity for {{Feature}} (GUIDE §9, decided: D9). MapStruct writes domain → entity and
 * fails the compile when an entity field is not mapped. Entity → domain goes through the
 * domain's {@code restore(…)}: a domain object is never filled field by field.
 */
@Mapper
public interface {{Feature}}EntityMapper {

    {{Feature}}Entity toEntity({{Feature}} {{featureCamel}});

    default {{Feature}} toDomain({{Feature}}Entity entity) {
        return {{Feature}}.restore(
                UUID.fromString(entity.getId()),
                UUID.fromString(entity.get{{Owner}}Id()),
                {{Feature}}Type.valueOf(entity.getType()),
                entity.getValue(),                                  // one line per column
                entity.getCreatedBy(),
                entity.getCreatedAt(),
                entity.getUpdatedBy(),
                entity.getUpdatedAt(),
                entity.getDeletedAt());
    }
}
