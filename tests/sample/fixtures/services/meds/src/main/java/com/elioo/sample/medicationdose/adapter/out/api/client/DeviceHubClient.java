package com.elioo.sample.medicationdose.adapter.out.api.client;

import java.time.Instant;

import com.elioo.sample.medicationdose.adapter.out.api.dto.DeviceHubMedicationDoseDto;

import reactor.core.publisher.Flux;

/** Sample fixture: the HTTP client the remote adapter template wraps. */
public interface DeviceHubClient {

    Flux<DeviceHubMedicationDoseDto> fetchSince(String patientId, Instant since);
}
