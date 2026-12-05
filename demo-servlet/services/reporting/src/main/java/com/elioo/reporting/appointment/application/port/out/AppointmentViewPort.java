package com.elioo.reporting.appointment.application.port.out;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.elioo.reporting.appointment.domain.AppointmentView;
import com.elioo.reporting.appointment.domain.DailyCount;

/**
 * Storage for the Appointment copy (GUIDE §9, §16). Every write is conditional on the version: the
 * answer is false when the event was older than the row, or repeated, and nothing changed.
 */
public interface AppointmentViewPort {

    /** Inserts the copy, or updates it when {@code view}'s version is newer; false: ignored. */
    boolean upsert(AppointmentView view);

    /** Marks the copy deleted at {@code version} and clears its data, or leaves a deleted marker for an id never seen. */
    boolean markDeleted(UUID id, long version);

    /** Removes the copy only when it is marked deleted. */
    boolean removeTombstoned(UUID id);

    /**
     * The live copies with status REQUESTED or CONFIRMED starting in [{@code from}, {@code toExclusive}),
     * counted per doctor per UTC day of the start, ordered by day, then doctor id.
     */
    List<DailyCount> dailyCounts(Instant from, Instant toExclusive);
}
