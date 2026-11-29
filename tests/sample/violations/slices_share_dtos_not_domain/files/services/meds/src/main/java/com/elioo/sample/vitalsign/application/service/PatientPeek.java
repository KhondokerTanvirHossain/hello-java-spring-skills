package com.elioo.sample.vitalsign.application.service;

import com.elioo.sample.patient.domain.Patient;

/** Violation: one slice reaching into another slice's domain. */
public final class PatientPeek {

    private PatientPeek() {
    }

    public static String identityOf(Patient patient) {
        return patient.identity();
    }
}
