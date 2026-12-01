package com.elioo.sample.vitalsign.application.service;

import java.util.Date;

/** Violation: reads the wall clock through java.util.Date (accepted: P29). */
public final class LegacyStamp {

    private LegacyStamp() {
    }

    public static Date now() {
        return new Date();
    }
}
