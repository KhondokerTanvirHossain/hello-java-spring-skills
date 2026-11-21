package com.elioo.sample.medicationdose.application.port.out;

import java.time.Instant;

import com.elioo.sample.medicationdose.domain.MedicationDose;

import reactor.core.publisher.Flux;

/** Sample fixture: the outbound port behind the remote client adapter template. */
public interface DeviceHubClientPort {

    Flux<MedicationDose> fetchSince(String patientId, Instant since);
}
