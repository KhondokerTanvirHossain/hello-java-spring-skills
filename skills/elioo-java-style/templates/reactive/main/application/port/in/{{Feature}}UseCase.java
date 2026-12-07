package {{root}}.{{feature}}.application.port.in;

import java.util.UUID;

import {{root}}.core.idempotency.IdempotencyKey;
import {{root}}.core.security.Caller;
import {{root}}.{{feature}}.application.port.in.dto.request.Create{{Feature}}RequestDto;
import {{root}}.{{feature}}.application.port.in.dto.response.{{Feature}}ResponseDto;
import {{root}}.{{feature}}.domain.{{Feature}}Type;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * What the slice offers (GUIDE §4, §6). Takes and returns DTOs, never domain objects, so another
 * slice depends on this contract, not on the domain (decided: D16). The {@link Caller} is the
 * verified caller; unit tests build one directly.
 */
public interface {{Feature}}UseCase {

    /**
     * Idempotent (GUIDE §9, accepted: P44): a retry with the same {@code key} and request answers the
     * record the first one created, re-read as it is now, and writes nothing.
     */
    Mono<{{Feature}}ResponseDto> create(Caller caller, Create{{Feature}}RequestDto request, IdempotencyKey key);

    Flux<{{Feature}}ResponseDto> listOwn(Caller caller, {{Feature}}Type type);

    /** The caller's own record; {@code {{FEATURE}}_NOT_FOUND} for anyone else's, never 403. */
    Mono<{{Feature}}ResponseDto> getOwn(Caller caller, UUID id);
}
