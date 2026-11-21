package {{root}}.{{feature}}.application.service;

import java.time.Clock;
import java.time.Instant;

import org.springframework.stereotype.Service;

import {{root}}.core.util.PiiMasker;
import {{root}}.core.util.exception.AppException;
import {{root}}.core.util.exception.ErrorCodes;
import {{root}}.core.validation.ErrorCode;
import {{root}}.{{owner}}.application.port.in.{{Owner}}UseCase;
import {{root}}.{{owner}}.domain.{{Owner}};
import {{root}}.{{feature}}.application.port.in.{{Feature}}UseCase;
import {{root}}.{{feature}}.application.port.in.dto.request.Create{{Feature}}RequestDto;
import {{root}}.{{feature}}.application.port.in.dto.response.{{Feature}}ResponseDto;
import {{root}}.{{feature}}.application.port.out.{{Feature}}PersistencePort;
import {{root}}.{{feature}}.domain.{{Feature}};
import {{root}}.{{feature}}.domain.{{Feature}}Type;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Implements {@link {{Feature}}UseCase}.
 *
 * <p>Identity resolves to the {{owner}} through {@link {{Owner}}UseCase}; another slice is
 * reached only through its use case. Logs follow GUIDE §7: DEBUG entry, WARN where a request
 * is rejected, INFO outcome, DEBUG pass-through with {@code ErrorCodes.of(e)}. Values are
 * never logged, only ids.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class {{Feature}}Service implements {{Feature}}UseCase {

    private final {{Owner}}UseCase {{ownerCamel}}UseCase;
    private final {{Feature}}PersistencePort {{featureCamel}}PersistencePort;
    private final Clock clock;

    @Override
    public Mono<{{Feature}}ResponseDto> create(String identity, Create{{Feature}}RequestDto request) {
        log.debug("Creating {{featureCamel}}: type={}", request.getType());

        return resolve{{Owner}}(identity)
                .flatMap({{ownerCamel}} -> {
                    {{Feature}} candidate = {{Feature}}.builder()
                            .{{ownerCamel}}Id({{ownerCamel}}.getId())
                            .type(request.getType())
                            .value(request.getValue())
                            .createdBy({{ownerCamel}}.getId())
                            .createdAt(Instant.now(clock))
                            .build();

                    if (!candidate.hasValidValue()) {
                        log.warn("{{Feature}} rejected: {{ownerCamel}}Id={}, type={}, code={}",
                                {{ownerCamel}}.getId(), candidate.getType(), ErrorCode.{{FEATURE}}_VALUE_INVALID);
                        return Mono.<{{Feature}}>error(new AppException(ErrorCode.{{FEATURE}}_VALUE_INVALID));
                    }
                    return {{featureCamel}}PersistencePort.create(candidate);
                })
                .map({{Feature}}ResponseDto::from)
                .doOnSuccess(saved -> log.info("{{Feature}} created: id={}, {{ownerCamel}}Id={}, type={}",
                        saved.getId(), saved.get{{Owner}}Id(), saved.getType()))
                .doOnError(e -> log.debug("Creating {{featureCamel}} failed: type={}, error={}",
                        request.getType(), ErrorCodes.of(e)));
    }

    @Override
    public Flux<{{Feature}}ResponseDto> listOwn(String identity, {{Feature}}Type type) {
        log.debug("Listing {{featureCamel}}: type={}", type);

        return resolve{{Owner}}(identity)
                .flatMapMany({{ownerCamel}} -> {{featureCamel}}PersistencePort.findLiveBy{{Owner}}IdAndType({{ownerCamel}}.getId(), type))
                .map({{Feature}}ResponseDto::from)
                .doOnComplete(() -> log.debug("Listed {{featureCamel}}: type={}", type))
                .doOnError(e -> log.debug("Listing {{featureCamel}} failed: type={}, error={}", type, ErrorCodes.of(e)));
    }

    /**
     * identity -> {{owner}}. A miss is a rejected request (WARN), not a system fault.
     */
    private Mono<{{Owner}}> resolve{{Owner}}(String identity) {
        return {{ownerCamel}}UseCase.findByIdentity(identity)
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn("{{Owner}} not found: identity={}", PiiMasker.username(identity));
                    return Mono.error(new AppException(ErrorCode.{{OWNER}}_NOT_FOUND));
                }));
    }
}
