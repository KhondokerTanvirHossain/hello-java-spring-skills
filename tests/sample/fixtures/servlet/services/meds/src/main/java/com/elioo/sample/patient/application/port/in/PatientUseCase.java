package com.elioo.sample.patient.application.port.in;

import com.elioo.sample.patient.application.port.in.dto.response.PatientRefDto;

/** Sample fixture: the owner slice's inbound port, as templates/README.md expects it on the servlet stack. */
public interface PatientUseCase {

    /** The live patient with this identity; {@code PATIENT_NOT_FOUND} when there is none. */
    PatientRefDto findByIdentity(String identity);
}
