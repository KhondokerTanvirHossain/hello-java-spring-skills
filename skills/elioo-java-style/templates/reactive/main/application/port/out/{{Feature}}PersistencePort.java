package {{root}}.{{feature}}.application.port.out;

import java.util.UUID;

import {{root}}.{{feature}}.domain.{{Feature}};
import {{root}}.{{feature}}.domain.{{Feature}}Type;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Storage for {{Feature}} (GUIDE §9). Speaks domain types; every read is scoped to an owner. */
public interface {{Feature}}PersistencePort {

    Mono<{{Feature}}> create({{Feature}} {{featureCamel}});

    Flux<{{Feature}}> findLiveBy{{Owner}}IdAndType(UUID {{ownerCamel}}Id, {{Feature}}Type type);

    /** Empty when the id does not exist, is deleted, or belongs to another {{owner}}. */
    Mono<{{Feature}}> findLiveByIdAnd{{Owner}}Id(UUID id, UUID {{ownerCamel}}Id);
}
