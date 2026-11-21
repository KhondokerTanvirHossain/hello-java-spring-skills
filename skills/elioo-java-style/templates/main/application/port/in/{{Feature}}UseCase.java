package {{root}}.{{feature}}.application.port.in;

import java.util.UUID;

import {{root}}.{{feature}}.application.port.in.dto.request.Create{{Feature}}RequestDto;
import {{root}}.{{feature}}.application.port.in.dto.response.{{Feature}}ResponseDto;
import {{root}}.{{feature}}.domain.{{Feature}}Type;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * What the slice offers (GUIDE §4, §6). Takes and returns DTOs, never domain objects, so another
 * slice depends on this contract, not on the domain (decided: D16).
 */
public interface {{Feature}}UseCase {

    Mono<{{Feature}}ResponseDto> create(String identity, Create{{Feature}}RequestDto request);

    Flux<{{Feature}}ResponseDto> listOwn(String identity, {{Feature}}Type type);

    /** The caller's own record; {@code {{FEATURE}}_NOT_FOUND} for anyone else's, never 403. */
    Mono<{{Feature}}ResponseDto> getOwn(String identity, UUID id);
}
