package {{root}}.{{feature}}.adapter.out.persistence.repository;

import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.domain.ReactiveAuditorAware;
import org.springframework.data.r2dbc.core.R2dbcEntityTemplate;
import org.springframework.stereotype.Repository;

import {{root}}.core.base.OwnedRepositoryCustomImpl;
import {{root}}.{{feature}}.adapter.out.persistence.entity.{{Feature}}Entity;

/**
 * Custom fragment for {@link {{Feature}}R2dbcRepository}.
 *
 * <p>Spring Data finds it by the exact name {@code <RepositoryInterfaceName>Impl}; a missing or
 * misspelt one fails context startup.
 */
@Repository
public class {{Feature}}R2dbcRepositoryImpl extends OwnedRepositoryCustomImpl<{{Feature}}Entity> {

    public {{Feature}}R2dbcRepositoryImpl(R2dbcEntityTemplate entityTemplate, DateTimeProvider dateTimeProvider,
                                          ReactiveAuditorAware<String> auditor) {
        super(entityTemplate, {{Feature}}Entity.class, "{{ownerCamel}}Id", dateTimeProvider, auditor);
    }
}
