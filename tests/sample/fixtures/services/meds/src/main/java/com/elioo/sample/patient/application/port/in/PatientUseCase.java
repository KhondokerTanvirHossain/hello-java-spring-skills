package com.elioo.sample.patient.application.port.in;

import com.elioo.sample.patient.application.port.in.dto.response.PatientRefDto;

import reactor.core.publisher.Mono;

/** Sample fixture: the owner slice's inbound port, as templates/README.md expects it. */
public interface PatientUseCase {

    Mono<PatientRefDto> findByIdentity(String identity);
}
