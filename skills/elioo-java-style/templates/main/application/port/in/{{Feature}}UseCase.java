package {{root}}.{{feature}}.application.port.in;

import {{root}}.{{feature}}.application.port.in.dto.request.Create{{Feature}}RequestDto;
import {{root}}.{{feature}}.application.port.in.dto.response.{{Feature}}ResponseDto;
import {{root}}.{{feature}}.domain.{{Feature}}Type;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Inbound port for a {{owner}}'s own {{Feature}} records.
 *
 * <p>The caller is identified by the identity the edge injects; the token is never
 * re-validated here. This interface is the slice's public surface: other slices call it,
 * never the service behind it.
 */
public interface {{Feature}}UseCase {

    /**
     * Records a {{Feature}} for the {{owner}} identified by {@code identity}.
     * Errors: {{OWNER}}_NOT_FOUND, {{FEATURE}}_VALUE_INVALID, DATABASE_ERROR.
     */
    Mono<{{Feature}}ResponseDto> create(String identity, Create{{Feature}}RequestDto request);

    /**
     * Lists the {{owner}}'s live {{Feature}} records of one type, newest first.
     */
    Flux<{{Feature}}ResponseDto> listOwn(String identity, {{Feature}}Type type);
}
