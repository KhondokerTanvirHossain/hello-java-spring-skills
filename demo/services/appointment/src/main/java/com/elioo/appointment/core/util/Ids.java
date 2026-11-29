package com.elioo.appointment.core.util;

import java.util.UUID;

import com.fasterxml.uuid.Generators;
import com.fasterxml.uuid.impl.TimeBasedEpochGenerator;

/**
 * New ids (GUIDE §9, decided: D10): UUIDv7, stored in a Postgres {@code uuid} column. Version 7
 * is time-ordered, so inserts append to the end of the primary-key index and ids sort by
 * creation. An id is not a secret: it may reveal when its row was created.
 */
public final class Ids {

    private static final TimeBasedEpochGenerator GENERATOR = Generators.timeBasedEpochGenerator();

    private Ids() {
    }

    public static UUID newId() {
        return GENERATOR.generate();
    }
}
