package {{root}}.{{feature}}.adapter.out.persistence.repository;

import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.domain.ReactiveAuditorAware;
import org.springframework.data.r2dbc.core.R2dbcEntityTemplate;
import org.springframework.stereotype.Repository;

import {{root}}.core.base.BaseRepositoryCustomImpl;
import {{root}}.{{feature}}.adapter.out.persistence.entity.{{Feature}}Entity;

/**
 * Custom fragment for {@link {{Feature}}R2dbcRepository}.
 *
 * <p>Spring Data finds it by the exact name {@code <RepositoryInterfaceName>Impl}; a missing or
 * misspelt one fails context startup.
 */
@Repository
public class {{Feature}}R2dbcRepositoryImpl extends BaseRepositoryCustomImpl<{{Feature}}Entity> {

    public {{Feature}}R2dbcRepositoryImpl(R2dbcEntityTemplate entityTemplate, DateTimeProvider dateTimeProvider,
                                          ReactiveAuditorAware<String> auditor) {
        super(entityTemplate, {{Feature}}Entity.class, dateTimeProvider, auditor);
    }
}
