package com.elioo.sample.vitalsign.application.port.in.dto.response;

/** Violation: a DTO that is a mutable class instead of a record. */
public class LegacyReadingDto {

    private String id;

    public String getId() {
        return id;
    }
}
