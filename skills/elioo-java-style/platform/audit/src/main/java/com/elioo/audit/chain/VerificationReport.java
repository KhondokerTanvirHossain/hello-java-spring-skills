package com.elioo.audit.chain;

import java.time.Instant;
import java.util.List;

/**
 * What one verification found (GUIDE §17): one result per stream, in stream order, each with the first
 * problem met on it, if any.
 *
 * @param intact    true when no stream has a problem
 * @param checkedAt when the verification ran
 * @param streams   one result per stream checked; from {@code verifyAll}, also every digest rejected (its
 *                  signature fails, or it is not a digest at all), under its own name, with
 *                  {@link Problem#DIGEST_SIGNATURE_INVALID}
 */
public record VerificationReport(boolean intact, Instant checkedAt, List<StreamResult> streams) {

    public VerificationReport {
        streams = List.copyOf(streams);
    }

    /** What can be wrong with a stream. */
    public enum Problem {
        /** The row's hash is not the hash of its own fields: the row was edited. */
        HASH_MISMATCH,
        /** The row's {@code prev_hash} is not the previous row's (or anchor's) hash. */
        PREV_HASH_MISMATCH,
        /** A row before this one is gone, with no anchor in its place. */
        MISSING_ROW,
        /** {@code stream_head} does not point at the stream's last row or anchor. */
        HEAD_MISMATCH,
        /** A signed digest's head is not the row or anchor at its seq: the chain was rewritten. */
        DIGEST_MISMATCH,
        /** A digest's signature does not hold: the digest was edited, or signed with another key. */
        DIGEST_SIGNATURE_INVALID,
        /** A row of a tenant's stream names another tenant, or none; or a stream of no tenant names one. */
        TENANT_MISMATCH,
        /** A signed digest's head of a removed stream is past the head recorded when it was removed, or differs at it. */
        REMOVED_HEAD_MISMATCH
    }

    /**
     * One stream's result.
     *
     * @param stream         {@code <topic>:<partition>}, {@code <slug>/<topic>:<partition>} or {@code console}
     * @param rowsChecked    the rows read, up to and including the first broken one
     * @param firstBrokenSeq the seq the problem is at; null when the stream is intact
     * @param problem        the first problem; null when the stream is intact
     */
    public record StreamResult(String stream, long rowsChecked, Long firstBrokenSeq, Problem problem) {

        public boolean intact() {
            return problem == null;
        }
    }
}
