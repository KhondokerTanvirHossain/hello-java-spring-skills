package com.elioo.sample.vitalsign.adapter.out.api.client;

import java.time.Instant;
import java.util.List;

import com.elioo.sample.vitalsign.adapter.out.api.dto.DeviceHubVitalSignDto;

/** Sample fixture: the HTTP client the remote adapter template wraps. */
public interface DeviceHubClient {

    List<DeviceHubVitalSignDto> fetchSince(String patientId, Instant since);
}
