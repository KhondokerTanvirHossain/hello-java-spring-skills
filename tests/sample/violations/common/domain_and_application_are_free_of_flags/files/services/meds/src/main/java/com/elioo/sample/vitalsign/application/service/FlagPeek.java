package com.elioo.sample.vitalsign.application.service;

import com.elioo.sample.core.flags.Unreleased;

/** Violation: an application class that depends on the flags package. */
public final class FlagPeek {

    private FlagPeek() {
    }

    @Unreleased
    public static String peek() {
        return "peek";
    }
}
