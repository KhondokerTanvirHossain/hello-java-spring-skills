package com.elioo.appointment.core.util.exception;

import com.elioo.appointment.core.validation.ErrorCode;

import lombok.Getter;

/**
 * The one exception type the code throws for business and infrastructure errors (GUIDE §8).
 *
 * <p>{@code details} carries ids or field names, never personal data: it can reach the
 * response (P2).
 */
@Getter
public class AppException extends RuntimeException {

    private final ErrorCode errorCode;
    private final String details;

    public AppException(ErrorCode errorCode) {
        super(errorCode.getMessage());
        this.errorCode = errorCode;
        this.details = null;
    }

    public AppException(ErrorCode errorCode, String details) {
        super(details != null ? details : errorCode.getMessage());
        this.errorCode = errorCode;
        this.details = details;
    }

    public AppException(ErrorCode errorCode, String details, Throwable cause) {
        super(details != null ? details : errorCode.getMessage(), cause);
        this.errorCode = errorCode;
        this.details = details;
    }

    public int getHttpStatus() {
        return errorCode.getHttpStatus();
    }
}
