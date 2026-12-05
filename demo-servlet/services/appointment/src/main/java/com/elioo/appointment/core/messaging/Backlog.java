package com.elioo.appointment.core.messaging;

import java.time.Duration;

/**
 * The outbox's unpublished rows (spec §5.5: {@code elioo.outbox.backlog} and
 * {@code elioo.outbox.oldest.age}).
 *
 * @param rows      how many rows wait
 * @param oldestAge how long the oldest has waited; zero when none waits
 */
public record Backlog(long rows, Duration oldestAge) {
}
