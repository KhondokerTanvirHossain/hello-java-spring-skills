package com.elioo.appointment.core.idempotency;

import java.util.UUID;

import reactor.core.publisher.Mono;

/**
 * Idempotency-Key for a use case (P44). The use case claims the key first, inside its own reactive
 * transaction, then does its write, then records what it produced with {@link #complete}, all in
 * that one transaction: a rollback (an error, or a client that disconnects and cancels the chain)
 * releases the key, and a commit keeps the key and the write together.
 */
public interface IdempotencyPort {

    /**
     * Claims the key for this request. {@link Claim.Claimed}: run the request. {@link Claim.Replay}:
     * the same request already finished; answer with its result and write nothing. A key held by a
     * request still running is waited for, at most 5 s, then {@code IDEMPOTENCY_IN_PROGRESS}; a key
     * sent with another request is {@code IDEMPOTENCY_KEY_REUSED}.
     */
    Mono<Claim> claim(IdempotencyKey key);

    /**
     * Records the result of a key claimed in this transaction; required before the transaction
     * commits. A key this transaction did not claim is refused, so a stored result is never
     * overwritten.
     */
    Mono<Void> complete(IdempotencyKey key, String resultType, UUID resultId, int statusCode);
}
