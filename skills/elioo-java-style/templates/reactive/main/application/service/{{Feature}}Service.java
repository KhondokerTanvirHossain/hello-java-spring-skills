package {{root}}.{{feature}}.application.service;

import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import {{root}}.core.idempotency.Claim;
import {{root}}.core.idempotency.IdempotencyKey;
import {{root}}.core.idempotency.IdempotencyPort;
import {{root}}.core.security.Caller;
import {{root}}.core.util.exception.AppException;
import {{root}}.core.util.exception.ErrorCodes;
import {{root}}.core.validation.ErrorCode;
import {{root}}.{{owner}}.application.port.in.{{Owner}}UseCase;
import {{root}}.{{owner}}.application.port.in.dto.response.{{Owner}}RefDto;
import {{root}}.{{feature}}.application.mapper.{{Feature}}ResponseMapper;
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
 * Implements {@link {{Feature}}UseCase}. It orchestrates: resolve the {{owner}}, build through the
 * domain factory, save, map. The rule itself is the domain's ({{Feature}}.create; decided: D6).
 *
 * <p>The verified caller resolves to the {{owner}} through {@link {{Owner}}UseCase}, which returns a DTO:
 * another slice is reached only through its use case, never its domain (decided: D16). Every
 * read is scoped to the caller's {{owner}}: another owner's record is "not found", never 403.
 *
 * <p>{@code create} is idempotent (GUIDE §9, accepted: P44): one chain in one reactive transaction,
 * {@link IdempotencyPort#claim} first and {@link IdempotencyPort#complete} last. A replay re-reads
 * the first record through the owner-scoped read and writes nothing; a refusal, or a client that
 * disconnects and cancels the chain, rolls the claim back with everything else, so the retry runs
 * again.
 *
 * <p>Logs follow GUIDE §7: DEBUG entry, WARN where a request is rejected, INFO outcome, DEBUG
 * pass-through with {@code ErrorCodes.of(e)}. No field of the record is logged, enums included:
 * only ids and error codes (accepted: P32).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class {{Feature}}Service implements {{Feature}}UseCase {

    /** What {@code complete} records the key's result as. */
    private static final String RESULT_TYPE = "{{feature}}";

    private final {{Owner}}UseCase {{ownerCamel}}UseCase;
    private final {{Feature}}PersistencePort {{featureCamel}}PersistencePort;
    private final {{Feature}}ResponseMapper responseMapper;
    private final IdempotencyPort idempotencyPort;

    @Override
    @Transactional
    public Mono<{{Feature}}ResponseDto> create(Caller caller, Create{{Feature}}RequestDto request, IdempotencyKey key) {
        log.debug("Creating {{featureCamel}}");
        return idempotencyPort.claim(key)
                .flatMap(claim -> resolve{{Owner}}(caller).flatMap({{ownerCamel}} -> {
                    if (claim instanceof Claim.Replay replay) {
                        return replay(replay, {{ownerCamel}});
                    }
                    {{Feature}} candidate;
                    try {
                        candidate = {{Feature}}.create({{ownerCamel}}.id(), request.type(), request.value());
                    } catch (AppException e) {
                        log.warn("{{Feature}} rejected: {{ownerCamel}}Id={}, code={}",
                                {{ownerCamel}}.id(), e.getErrorCode());
                        return Mono.<{{Feature}}ResponseDto>error(e);
                    }
                    return {{featureCamel}}PersistencePort.create(candidate)
                            .map(responseMapper::toDto)
                            .flatMap(saved -> idempotencyPort.complete(key, RESULT_TYPE, saved.id(), 201).thenReturn(saved))
                            .doOnSuccess(saved -> log.info("{{Feature}} created: id={}, {{ownerCamel}}Id={}",
                                    saved.id(), saved.{{ownerCamel}}Id()));
                }))
                .doOnError(e -> log.debug("Creating {{featureCamel}} failed: error={}", ErrorCodes.of(e)));
    }

    @Override
    public Flux<{{Feature}}ResponseDto> listOwn(Caller caller, {{Feature}}Type type) {
        log.debug("Listing {{featureCamel}}");
        return resolve{{Owner}}(caller)
                .flatMapMany({{ownerCamel}} -> {{featureCamel}}PersistencePort.findLiveBy{{Owner}}IdAndType({{ownerCamel}}.id(), type))
                .map(responseMapper::toDto)
                .doOnComplete(() -> log.debug("Listed {{featureCamel}}"))
                .doOnError(e -> log.debug("Listing {{featureCamel}} failed: error={}", ErrorCodes.of(e)));
    }

    @Override
    public Mono<{{Feature}}ResponseDto> getOwn(Caller caller, UUID id) {
        log.debug("Reading {{featureCamel}}: id={}", id);
        return resolve{{Owner}}(caller)
                .flatMap({{ownerCamel}} -> {{featureCamel}}PersistencePort.findLiveByIdAnd{{Owner}}Id(id, {{ownerCamel}}.id())
                        .switchIfEmpty(Mono.defer(() -> {
                            log.warn("{{Feature}} not found for the caller: id={}, {{ownerCamel}}Id={}", id, {{ownerCamel}}.id());
                            return Mono.error(new AppException(ErrorCode.{{FEATURE}}_NOT_FOUND));
                        })))
                .map(responseMapper::toDto)
                .doOnSuccess(found -> log.debug("Read {{featureCamel}}: id={}", found.id()))
                .doOnError(e -> log.debug("Reading {{featureCamel}} failed: id={}, error={}", id, ErrorCodes.of(e)));
    }

    /** The first request's record as it is now, read as any read of it is; nothing is written. */
    private Mono<{{Feature}}ResponseDto> replay(Claim.Replay replay, {{Owner}}RefDto {{ownerCamel}}) {
        return {{featureCamel}}PersistencePort.findLiveByIdAnd{{Owner}}Id(replay.resultId(), {{ownerCamel}}.id())
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn("{{Feature}} replay found no record: id={}, {{ownerCamel}}Id={}", replay.resultId(), {{ownerCamel}}.id());
                    return Mono.error(new AppException(ErrorCode.{{FEATURE}}_NOT_FOUND));
                }))
                .map(responseMapper::toDto)
                .doOnSuccess(found -> log.info("{{Feature}} create replayed: id={}", found.id()));
    }

    private Mono<{{Owner}}RefDto> resolve{{Owner}}(Caller caller) {
        return {{ownerCamel}}UseCase.findByIdentity(caller.userId())
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn("{{Owner}} not found for the caller: userId={}", caller.userId());
                    return Mono.error(new AppException(ErrorCode.{{OWNER}}_NOT_FOUND));
                }));
    }
}
