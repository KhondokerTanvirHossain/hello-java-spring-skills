package {{root}}.{{feature}}.adapter.in.handler;

import java.util.Set;
import java.util.UUID;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;

import {{root}}.core.filters.HeaderNames;
import {{root}}.core.response.ApiResponse;
import {{root}}.core.response.PaginationMeta;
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
 * {@code onErrorResume}: errors reach the repo's one WebExceptionHandler.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class {{Feature}}Handler {

    private final {{Feature}}UseCase useCase;
    private final Validator validator;

    public Mono<ServerResponse> create(ServerRequest request) {
        String identity = request.headers().firstHeader(HeaderNames.IDENTITY);
        log.debug("POST {{resource}}");

        return request.bodyToMono(Create{{Feature}}RequestDto.class)
                .switchIfEmpty(Mono.error(new AppException(ErrorCode.FIELD_REQUIRED, "request body")))
                .flatMap(this::validate)
                .flatMap(body -> useCase.create(identity, body))
                .flatMap(created -> ServerResponse.status(HttpStatus.CREATED)
                        .bodyValue(ApiResponse.created(created, "{{Feature}} created successfully")))
                .doOnSuccess(response -> log.debug("POST {{resource}} done: status={}", response.statusCode()))
                .doOnError(e -> log.debug("POST {{resource}} failed: error={}", ErrorCodes.of(e)));
    }

    public Mono<ServerResponse> listOwn(ServerRequest request) {
        String identity = request.headers().firstHeader(HeaderNames.IDENTITY);
        // Parsing happens inside the chain: an exception thrown before the Mono exists skips
        // GlobalExceptionHandler and Boot answers 500 (GUIDE §6).
        return Mono.fromCallable(() -> request.queryParam("type")
                        .map({{Feature}}Handler::parseType)
                        .orElseThrow(() -> new AppException(ErrorCode.FIELD_REQUIRED, "type")))
                .doOnNext(type -> log.debug("GET {{resource}} type={}", type))
                .flatMap(type -> useCase.listOwn(identity, type).collectList())
                .flatMap(records -> ServerResponse.ok().bodyValue(
                        ApiResponse.ok(records, "{{Feature}} records retrieved successfully", PaginationMeta.single(records.size()))))
                .doOnError(e -> log.debug("GET {{resource}} failed: error={}", ErrorCodes.of(e)));
    }

    public Mono<ServerResponse> getOwn(ServerRequest request) {
        String identity = request.headers().firstHeader(HeaderNames.IDENTITY);
        return Mono.fromCallable(() -> parseId(request.pathVariable("id")))
                .doOnNext(id -> log.debug("GET {{resource}}/{id} id={}", id))
                .flatMap(id -> useCase.getOwn(identity, id))
                .flatMap(found -> ServerResponse.ok().bodyValue(ApiResponse.ok(found, "{{Feature}} retrieved successfully")))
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

    private static {{Feature}}Type parseType(String value) {
        try {
            return {{Feature}}Type.valueOf(value);
        } catch (IllegalArgumentException e) {
            throw new AppException(ErrorCode.FIELD_INVALID, "type", e);
        }
    }

    /** Bean Validation by hand: functional endpoints have no @Valid. The detail names the field, never its value. */
    private <T> Mono<T> validate(T body) {
        Set<ConstraintViolation<T>> violations = validator.validate(body);
        if (violations.isEmpty()) {
            return Mono.just(body);
        }
        String field = violations.iterator().next().getPropertyPath().toString();
        log.warn("{{Feature}} request rejected: field={}, code={}", field, ErrorCode.FIELD_INVALID);
        return Mono.error(new AppException(ErrorCode.FIELD_INVALID, field));
    }
}
