package com.elioo.sample.vitalsign.adapter.in.handler;

import java.math.BigDecimal;

import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;

import com.elioo.sample.core.response.ApiResponse;
import com.elioo.sample.core.util.exception.AppException;
import com.elioo.sample.core.util.exception.ErrorCodes;
import com.elioo.sample.core.validation.ErrorCode;
import com.elioo.sample.vitalsign.application.port.in.RoundedReadingUseCase;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Binds the rounded-reading request (sample fixture, functional mode, GUIDE §15), calls the use
 * case and wraps the result in {@link ApiResponse}. Errors are signalled in the Mono, never thrown.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class RoundedReadingHandler {

    private final RoundedReadingUseCase useCase;

    public Mono<ServerResponse> round(ServerRequest request) {
        // Parsing happens inside the chain: an exception thrown before the Mono exists skips
        // GlobalExceptionHandler (GUIDE §6).
        return Mono.fromCallable(() -> request.queryParam("value")
                        .map(RoundedReadingHandler::parseValue)
                        .orElseThrow(() -> new AppException(ErrorCode.FIELD_REQUIRED, "value")))
                .doOnNext(value -> log.debug("GET rounded-readings"))
                .flatMap(useCase::round)
                .flatMap(rounded -> ServerResponse.ok().bodyValue(ApiResponse.ok(rounded, "Reading rounded successfully")))
                .doOnError(e -> log.debug("GET rounded-readings failed: error={}", ErrorCodes.of(e)));
    }

    /** A value that is not a number is the client's mistake: 400 REQUEST_INVALID, never 500. */
    private static BigDecimal parseValue(String value) {
        try {
            return new BigDecimal(value);
        } catch (NumberFormatException e) {
            throw new AppException(ErrorCode.REQUEST_INVALID, "value", e);
        }
    }
}
