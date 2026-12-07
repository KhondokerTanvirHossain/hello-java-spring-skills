package com.elioo.appointment.core.messaging;

/**
 * What one relay round did (spec §5.3).
 *
 * @param leader whether this instance held the relay lock in this round
 * @param read   the unpublished rows read
 * @param sent   the rows sent and marked published: the unbroken run from the start of the batch
 * @param failed whether a send failed, ending the round early
 */
public record RoundResult(boolean leader, int read, int sent, boolean failed) {
}
