package com.elioo.sample.vitalsign.application.port.out;

import java.time.Instant;

import com.elioo.sample.vitalsign.domain.VitalSign;

import reactor.core.publisher.Flux;

/** Sample fixture: the outbound port behind the remote client adapter template. */
public interface DeviceHubClientPort {

    Flux<VitalSign> fetchSince(String patientId, Instant since);
}
