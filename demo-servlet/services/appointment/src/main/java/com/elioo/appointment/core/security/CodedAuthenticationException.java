package com.elioo.appointment.core.security;

import org.springframework.security.authentication.AuthenticationServiceException;

import com.elioo.appointment.core.validation.ErrorCode;

/**
 * An authentication that cannot be decided now, for a reason the caller is told by its own code instead of the generic
 * "authentication service unavailable" (the tenancy layer's issuer resolver answers a realm it does not know yet, P51).
 * {@code SecurityConfig}'s failure handler writes the code's envelope, with the code's own status and headers.
 */
public class CodedAuthenticationException extends AuthenticationServiceException {

    private final ErrorCode errorCode;

    public CodedAuthenticationException(ErrorCode errorCode) {
        super(errorCode.name());
        this.errorCode = errorCode;
    }

    public ErrorCode errorCode() {
        return errorCode;
    }
}
