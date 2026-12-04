package com.elioo.appointment.core.idempotency;

import java.util.UUID;

/**
 * The outcome of claiming an Idempotency-Key (P44): this request runs ({@link Claimed}), or the
 * key already finished and its result is replayed ({@link Replay}).
 */
public sealed interface Claim permits Claim.Claimed, Claim.Replay {

    /** The key was free: the caller runs the request and records its result. */
    record Claimed() implements Claim { }

    /** The same request already finished: answer with the recorded result, run nothing. */
    record Replay(String resultType, UUID resultId, int statusCode) implements Claim { }
}
