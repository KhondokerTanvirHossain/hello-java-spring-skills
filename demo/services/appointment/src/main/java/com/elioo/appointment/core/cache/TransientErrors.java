package com.elioo.appointment.core.cache;

import java.util.concurrent.TimeoutException;

import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;

/**
 * The failures a cached value may answer for (GUIDE §9, accepted: P45): the remote could not be
 * reached ({@link WebClientRequestException}), did not answer in time ({@link TimeoutException},
 * from the adapter's {@code timeout(…)}), failed (a {@link WebClientResponseException} with a 5xx
 * status), or its circuit is open ({@link CallNotPermittedException}), anywhere in the cause chain.
 * A 4xx, a 404 included, is an answer, not an outage: it is never covered by a stale value.
 */
final class TransientErrors {

    private TransientErrors() {
    }

    static boolean isTransient(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof WebClientRequestException
                    || cause instanceof WebClientResponseException response && response.getStatusCode().is5xxServerError()
                    || cause instanceof CallNotPermittedException
                    || cause instanceof TimeoutException) {
                return true;
            }
        }
        return false;
    }
}
