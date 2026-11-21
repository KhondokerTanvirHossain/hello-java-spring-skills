package com.elioo.sample.vitalsign.adapter.out.api.client;

import java.time.Instant;

import com.elioo.sample.vitalsign.adapter.out.api.dto.DeviceHubVitalSignDto;

import reactor.core.publisher.Flux;

/** Sample fixture: the HTTP client the remote adapter template wraps. */
public interface DeviceHubClient {

    Flux<DeviceHubVitalSignDto> fetchSince(String patientId, Instant since);
}
