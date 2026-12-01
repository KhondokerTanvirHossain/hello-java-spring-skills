package {{root}}.{{feature}}.adapter.out.persistence.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mapstruct.factory.Mappers;

import {{root}}.{{feature}}.adapter.out.persistence.entity.{{Feature}}Entity;
import {{root}}.{{feature}}.domain.{{Feature}};
import {{root}}.{{feature}}.domain.{{Feature}}Type;

/**
 * Domain → entity → domain keeps every field (GUIDE §9, decided: D9). Asserted field by field:
 * an {@code equals} would hide a field both sides dropped.
 */
@DisplayName("{{Feature}}EntityMapper")
class {{Feature}}EntityMapperTest {

    private final {{Feature}}EntityMapper mapper = Mappers.getMapper({{Feature}}EntityMapper.class);

    @Test
    @DisplayName("a round trip keeps every field")
    void roundTripKeepsEveryField() {
        UUID id = UUID.fromString("00000000-0000-7000-8000-0000000000aa");
        UUID ownerId = UUID.fromString("00000000-0000-7000-8000-000000000001");
        Instant created = Instant.parse("2026-11-21T08:00:00Z");
        Instant updated = Instant.parse("2026-11-21T09:00:00Z");
        Instant deleted = Instant.parse("2026-11-21T10:00:00Z");
        {{Feature}} original = {{Feature}}.restore(id, ownerId, {{Feature}}Type.EXAMPLE, new BigDecimal("120.50"),
                "user-a", created, "user-b", updated, deleted);

        {{Feature}}Entity entity = mapper.toEntity(original);
        {{Feature}} back = mapper.toDomain(entity);

        assertThat(back.getId()).isEqualTo(id);
        assertThat(back.get{{Owner}}Id()).isEqualTo(ownerId);
        assertThat(back.getType()).isEqualTo({{Feature}}Type.EXAMPLE);
        assertThat(back.getValue()).isEqualByComparingTo("120.50");
        assertThat(back.getCreatedBy()).isEqualTo("user-a");
        assertThat(back.getCreatedAt()).isEqualTo(created);
        assertThat(back.getUpdatedBy()).isEqualTo("user-b");
        assertThat(back.getUpdatedAt()).isEqualTo(updated);
        assertThat(back.getDeletedAt()).isEqualTo(deleted);
    }
}
