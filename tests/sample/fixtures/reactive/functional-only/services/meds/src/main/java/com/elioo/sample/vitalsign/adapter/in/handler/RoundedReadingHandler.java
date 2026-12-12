package com.elioo.sample.vitalsign.adapter.in.handler;

import java.util.Set;
import java.util.stream.Collectors;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;

import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;

import com.elioo.sample.core.response.ApiResponse;
import com.elioo.sample.core.util.exception.AppException;
import com.elioo.sample.core.util.exception.ErrorCodes;
import com.elioo.sample.core.validation.ErrorCode;
import com.elioo.sample.vitalsign.application.port.in.RoundedReadingUseCase;
import com.elioo.sample.vitalsign.application.port.in.dto.request.RoundReadingRequestDto;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Binds the rounded-reading request (sample fixture, functional mode, GUIDE §15), validates it
 * through the injected {@link Validator}, calls the use case and wraps the result in
 * {@link ApiResponse}. The reading is in the body, never in the URL (P33). Errors are signalled in
 * the Mono, never thrown.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class RoundedReadingHandler {

    private final RoundedReadingUseCase useCase;
    private final Validator validator;

    public Mono<ServerResponse> round(ServerRequest request) {
        log.debug("POST rounded-readings");

        return request.bodyToMono(RoundReadingRequestDto.class)
                .switchIfEmpty(Mono.error(new AppException(ErrorCode.REQUEST_INVALID, "request body")))
                .flatMap(this::validate)
                .flatMap(body -> useCase.round(body.value()))
                .flatMap(rounded -> ServerResponse.ok().bodyValue(ApiResponse.ok(rounded, "Reading rounded successfully")))
                .doOnSuccess(response -> log.debug("POST rounded-readings done: status={}", response.statusCode()))
                .doOnError(e -> log.debug("POST rounded-readings failed: error={}", ErrorCodes.of(e)));
    }

    /**
     * Bean Validation by hand: functional endpoints have no @Valid. The detail names every invalid field,
     * sorted so that it is the same on every run, never a value: the codes the controller's binding answers.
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
        log.debug("RoundedReading request rejected: fields={}, code={}", fields, ErrorCode.FIELD_INVALID);
        return Mono.error(new AppException(ErrorCode.FIELD_INVALID, "Invalid fields: " + fields));
    }
}
