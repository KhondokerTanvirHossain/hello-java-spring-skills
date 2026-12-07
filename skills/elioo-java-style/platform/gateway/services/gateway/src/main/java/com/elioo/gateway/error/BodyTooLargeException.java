package com.elioo.gateway.error;

/** A request body went over its limit, by its Content-Length or as it streamed (answered 413 PAYLOAD_TOO_LARGE). */
public final class BodyTooLargeException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public BodyTooLargeException(long limitBytes) {
        super("Request body over the limit of " + limitBytes + " bytes");
    }
}
