package com.elioo.appointment.core.messaging;

/**
 * An event a consumer cannot apply: unreadable JSON, a missing or wrong field (spec §5.4). It is
 * never retried in place: after its attempts it goes to the dead-letter topic. The reason names the
 * field, never a value: the message reaches logs and the dead letter's headers (D17).
 */
public class InvalidEventException extends RuntimeException {

    public InvalidEventException(String reason) {
        super(reason);
    }
}
