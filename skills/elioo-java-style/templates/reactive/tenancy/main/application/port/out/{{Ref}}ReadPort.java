package {{root}}.{{feature}}.application.port.out;

import {{root}}.{{feature}}.application.port.out.dto.{{Ref}}View;

import reactor.core.publisher.Mono;

/**
 * Reads the {{Ref}} reference data (GUIDE §10, P51): shared by every tenant, read in the caller's tenant transaction
 * and never written by the service. An unknown code is an empty {@code Mono}.
 */
public interface {{Ref}}ReadPort {

    Mono<{{Ref}}View> findByCode(String code);
}
