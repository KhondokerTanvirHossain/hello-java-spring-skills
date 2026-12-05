package {{root}}.{{feature}}.adapter.out.persistence.mapper;

import org.mapstruct.Mapper;
import org.mapstruct.Mapping;

import {{root}}.{{feature}}.adapter.out.persistence.entity.{{Source}}ViewEntity;
import {{root}}.{{feature}}.domain.{{Source}}View;

/**
 * Domain ↔ entity for the {{Source}} copy (GUIDE §9, decided: D9). The domain's version is the row's
 * {@code source_version}; a copy written from the domain is live. Entity → domain goes through
 * {@code restore(…)}.
 */
@Mapper
public interface {{Source}}ViewEntityMapper {

    @Mapping(target = "sourceVersion", source = "version")
    @Mapping(target = "deleted", constant = "false")
    {{Source}}ViewEntity toEntity({{Source}}View view);

    default {{Source}}View toDomain({{Source}}ViewEntity entity) {
        return {{Source}}View.restore(
                entity.getId(),
                entity.getSourceVersion(),
                entity.get{{Owner}}Id(),
                entity.getType());                                  // one line per column
    }
}
