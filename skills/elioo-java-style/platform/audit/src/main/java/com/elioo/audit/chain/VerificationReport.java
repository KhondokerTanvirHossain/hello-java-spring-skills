package com.elioo.audit.chain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * What one verification found (GUIDE §17): one result per stream, in stream order, each with the first
 * problem met on it, if any. A stream removed with its tenant is no problem, and is not intact either: it is reported
 * as removed, by the command named in {@code tenant_removal}.
 *
 * @param intact    true when no stream has a problem (a removed stream is none)
 * @param checkedAt when the verification ran
 * @param streams   one result per stream checked; then, from every verification (all, entity, untenanted, tenant),
 *                  every digest rejected (its signature fails, or it is not a digest at all), under its own name,
 *                  with {@link Problem#DIGEST_SIGNATURE_INVALID}: it may have named a stream in scope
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
     * @param firstBrokenSeq the seq the problem is at; null when there is no problem
     * @param problem        the first problem; null when there is none
     * @param removal        the removal that took the stream, when it was removed with its tenant and nothing about it is
     *                       wrong; null otherwise
     */
    public record StreamResult(String stream, long rowsChecked, Long firstBrokenSeq, Problem problem, Removal removal) {

        /** A stream that was not removed. */
        public StreamResult(String stream, long rowsChecked, Long firstBrokenSeq, Problem problem) {
            this(stream, rowsChecked, firstBrokenSeq, problem, null);
        }

        /** Every row checked and none wrong: never a removed stream, which has no rows left to check. */
        public boolean intact() {
            return problem == null && removal == null;
        }

        /** Something about the stream is wrong: {@link #problem()} says what. */
        public boolean broken() {
            return problem != null;
        }

        /** The stream was removed with its tenant, by {@link #removal()}'s command. */
        public boolean removed() {
            return removal != null;
        }

        /** What the console and the run modes print for the stream: intact, removed by command …, or the problem. */
        public String verdict() {
            if (problem != null) {
                return problem.name();
            }
            return removal == null ? "intact"
                    : "removed by command " + removal.commandId() + " at " + removal.removedAt();
        }
    }

    /**
     * A stream's removal with its tenant, as {@code audit.tenant_removal} holds it. The function that wrote it also wrote
     * a {@code TENANT_STREAMS_REMOVED} row with the same command id in the {@code console} stream.
     *
     * @param commandId the registry's {@code remove-audit} command, or whatever id the caller of the function gave
     * @param removedAt when the stream was removed
     */
    public record Removal(UUID commandId, Instant removedAt) {
    }
}
