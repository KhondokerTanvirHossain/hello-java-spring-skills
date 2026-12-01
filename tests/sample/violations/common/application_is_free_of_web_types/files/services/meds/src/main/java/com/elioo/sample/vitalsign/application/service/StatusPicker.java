package com.elioo.sample.vitalsign.application.service;

import org.springframework.http.HttpStatus;

/** Violation: an application class that speaks HTTP. */
public final class StatusPicker {

    private StatusPicker() {
    }

    public static HttpStatus created() {
        return HttpStatus.CREATED;
    }
}
