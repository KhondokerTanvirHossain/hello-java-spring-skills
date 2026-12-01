package com.elioo.appointment.appointment.domain;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Where an appointment is in its life, and where it may go next (GUIDE §5): the transitions live
 * here, once, so no switch over the status spreads around the slice.
 *
 * <pre>
 *   REQUESTED ──accept──▶ CONFIRMED ──cancel──▶ CANCELLED
 *       │  └────decline──▶ DECLINED
 *       └──────cancel────────────────────────▶ CANCELLED
 * </pre>
 */
public enum AppointmentStatus {

    REQUESTED,
    CONFIRMED,
    DECLINED,
    CANCELLED;

    private static final Map<AppointmentStatus, Set<AppointmentStatus>> NEXT;

    static {
        Map<AppointmentStatus, Set<AppointmentStatus>> next = new EnumMap<>(AppointmentStatus.class);
        next.put(REQUESTED, EnumSet.of(CONFIRMED, DECLINED, CANCELLED));
        next.put(CONFIRMED, EnumSet.of(CANCELLED));
        next.put(DECLINED, EnumSet.noneOf(AppointmentStatus.class));
        next.put(CANCELLED, EnumSet.noneOf(AppointmentStatus.class));
        NEXT = Collections.unmodifiableMap(next);
    }

    /** Whether an appointment in this status may move to {@code next}. */
    public boolean canBecome(AppointmentStatus next) {
        return NEXT.get(this).contains(next);
    }
}
