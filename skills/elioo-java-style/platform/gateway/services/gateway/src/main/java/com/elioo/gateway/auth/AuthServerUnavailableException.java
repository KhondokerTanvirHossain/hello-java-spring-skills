package com.elioo.gateway.auth;

/**
 * The auth server gave no usable answer in time: its token endpoint could not be reached, timed out or
 * answered 5xx, or a session's refresh by another request brought no fresh token. Never a verdict on the
 * caller, so never 401: the gateway answers 503 {@code DOWNSTREAM_UNAVAILABLE} with {@code Retry-After}
 * (the token check for a refresh, {@code GatewayErrorHandler} at the sign-in callback).
 */
public class AuthServerUnavailableException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public AuthServerUnavailableException(String reason) {
        super(reason);
    }

    public AuthServerUnavailableException(String reason, Throwable cause) {
        super(reason, cause);
    }
}
