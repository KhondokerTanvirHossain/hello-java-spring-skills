package com.elioo.audit.chain;

import java.util.Map;

/**
 * A tenant's verification with the snapshot it was made in: for each stream, the highest {@code seq} the stream's own
 * repeatable-read snapshot held, the very snapshot its {@link VerificationReport.StreamResult} was computed in. A
 * reader that takes no row of a stream past that {@code seq} reads what was verified, however many rows arrived since.
 *
 * @param report  the verification, as {@link ChainVerifier#verifyTenant} reports it
 * @param lastSeq per stream with rows, the highest seq in the verified snapshot; a stream with no rows has no entry
 */
public record TenantVerification(VerificationReport report, Map<String, Long> lastSeq) {

    public TenantVerification {
        lastSeq = Map.copyOf(lastSeq);
    }
}
