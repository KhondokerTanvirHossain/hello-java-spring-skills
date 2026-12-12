package {{root}}.{{feature}}.adapter.in.handler;

import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;

import {{root}}.core.idempotency.IdempotencyKeyArgumentResolver;
import {{root}}.core.response.ApiResponse;
import {{root}}.core.response.PaginationMeta;
import {{root}}.core.security.CallerArgumentResolver;
import {{root}}.core.util.exception.AppException;
import {{root}}.core.util.exception.ErrorCodes;
import {{root}}.core.validation.ErrorCode;
import {{root}}.{{feature}}.application.port.in.{{Feature}}UseCase;
import {{root}}.{{feature}}.application.port.in.dto.request.Create{{Feature}}RequestDto;
import {{root}}.{{feature}}.domain.{{Feature}}Type;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Binds {{Feature}} requests, validates them through the injected {@link Validator}, calls the
 * use case and wraps the result in {@link ApiResponse}. No business rule and no
 * {@code onErrorResume}: errors reach GlobalExceptionHandler, signalled in the Mono, never thrown.
 *
 * <p>It answers a bad request with the codes the controller template's binding gets from the kit's
 * GlobalExceptionHandler, so one API has one error contract whichever style serves it (GUIDE §6, §8):
 * a missing body, or a missing or unparsable parameter, is 400 {@code REQUEST_INVALID}; a body that
 * breaks its constraints is 400 {@code FIELD_INVALID} naming every such field ({@code Invalid fields: …}).
 *
 * <p>The create is idempotent (GUIDE §6, accepted: P44): its key comes from
 * {@link IdempotencyKeyArgumentResolver#from}, so a request without {@code Idempotency-Key} is 400
 * {@code FIELD_REQUIRED}, and the use case gets the key completed with the validated body.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class {{Feature}}Handler {

    private final {{Feature}}UseCase useCase;
    private final Validator validator;

    public Mono<ServerResponse> create(ServerRequest request) {
        log.debug("POST {{resource}}");

        Mono<Create{{Feature}}RequestDto> body = request.bodyToMono(Create{{Feature}}RequestDto.class)
                .switchIfEmpty(Mono.error(new AppException(ErrorCode.REQUEST_INVALID, "request body")))
                .flatMap(this::validate);
        return Mono.zip(IdempotencyKeyArgumentResolver.from(request), CallerArgumentResolver.from(request), body)
                .flatMap(args -> useCase.create(args.getT2(), args.getT3(), args.getT1().withCommand(args.getT3())))
                .flatMap(created -> ServerResponse.status(HttpStatus.CREATED)
                        .bodyValue(ApiResponse.created(created, "{{Feature}} created successfully")))
                .doOnSuccess(response -> log.debug("POST {{resource}} done: status={}", response.statusCode()))
                .doOnError(e -> log.debug("POST {{resource}} failed: error={}", ErrorCodes.of(e)));
    }

    public Mono<ServerResponse> listOwn(ServerRequest request) {
        // Parsing happens inside the chain: an exception thrown before the Mono exists skips
        // GlobalExceptionHandler and Boot answers 500 (GUIDE §6).
        return Mono.fromCallable(() -> request.queryParam("type")
                        .map({{Feature}}Handler::parseType)
                        .orElseThrow(() -> new AppException(ErrorCode.REQUEST_INVALID, "type")))
                .doOnNext(type -> log.debug("GET {{resource}}"))
                .flatMap(type -> CallerArgumentResolver.from(request).flatMap(caller -> useCase.listOwn(caller, type).collectList()))
                .flatMap(records -> ServerResponse.ok().bodyValue(
                        ApiResponse.ok(records, "{{Feature}} records retrieved successfully", PaginationMeta.single(records.size()))))
                .doOnSuccess(response -> log.debug("GET {{resource}} done: status={}", response.statusCode()))
                .doOnError(e -> log.debug("GET {{resource}} failed: error={}", ErrorCodes.of(e)));
    }

    public Mono<ServerResponse> getOwn(ServerRequest request) {
        return Mono.fromCallable(() -> parseId(request.pathVariable("id")))
                .doOnNext(id -> log.debug("GET {{resource}}/{id} id={}", id))
                .flatMap(id -> CallerArgumentResolver.from(request).flatMap(caller -> useCase.getOwn(caller, id)))
                .flatMap(found -> ServerResponse.ok().bodyValue(ApiResponse.ok(found, "{{Feature}} retrieved successfully")))
                .doOnSuccess(response -> log.debug("GET {{resource}}/{id} done: status={}", response.statusCode()))
                .doOnError(e -> log.debug("GET {{resource}}/{id} failed: error={}", ErrorCodes.of(e)));
    }

    /** A malformed id is the client's mistake: 400 REQUEST_INVALID, never 500. */
    private static UUID parseId(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new AppException(ErrorCode.REQUEST_INVALID, "id", e);
        }
    }

    /** An unknown type is a parameter that does not bind: 400 REQUEST_INVALID, as for the controller. */
    private static {{Feature}}Type parseType(String value) {
        try {
            return {{Feature}}Type.valueOf(value);
        } catch (IllegalArgumentException e) {
            throw new AppException(ErrorCode.REQUEST_INVALID, "type", e);
        }
    }

    /**
     * Bean Validation by hand: functional endpoints have no @Valid. The detail names every invalid field,
     * sorted so that it is the same on every run (the validator's set has no order), never a value.
     */
    private <T> Mono<T> validate(T body) {
        Set<ConstraintViolation<T>> violations = validator.validate(body);
        if (violations.isEmpty()) {
            return Mono.just(body);
        }
        String fields = violations.stream()
                .map(violation -> violation.getPropertyPath().toString())
                .distinct()
                .sorted()
                .collect(Collectors.joining(", "));
        log.debug("{{Feature}} request rejected: fields={}, code={}", fields, ErrorCode.FIELD_INVALID);
        return Mono.error(new AppException(ErrorCode.FIELD_INVALID, "Invalid fields: " + fields));
    }
}
