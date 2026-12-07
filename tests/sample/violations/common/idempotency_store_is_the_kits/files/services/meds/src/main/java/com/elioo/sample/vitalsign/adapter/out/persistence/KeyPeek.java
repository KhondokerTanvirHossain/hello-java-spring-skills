package com.elioo.sample.vitalsign.adapter.out.persistence;

import com.elioo.sample.core.idempotency.IdempotencyStore;

/**
 * Violation: a slice's adapter that reaches the kit's Idempotency-Key store, past IdempotencyPort
 * (P44): the table and its SQL are the kit's.
 */
public final class KeyPeek {

    private KeyPeek() {
    }

    static Object peek(IdempotencyStore store) {
        return store;
    }
}
