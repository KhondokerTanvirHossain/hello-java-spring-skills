package {{root}}.{{feature}}.application.port.out;

import {{root}}.{{feature}}.domain.{{Feature}};
import {{root}}.{{feature}}.domain.{{Feature}}Type;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Outbound persistence port for {{Feature}}. Domain types only, never entities; only the
 * operations this slice needs.
 */
public interface {{Feature}}PersistencePort {

    /**
     * Persists a new {{Feature}} (id assigned by the entity's {@code isNew()}).
     */
    Mono<{{Feature}}> create({{Feature}} {{featureCamel}});

    /**
     * A {{owner}}'s live records of one type, newest first.
     */
    Flux<{{Feature}}> findLiveBy{{Owner}}IdAndType(String {{ownerCamel}}Id, {{Feature}}Type type);
}
