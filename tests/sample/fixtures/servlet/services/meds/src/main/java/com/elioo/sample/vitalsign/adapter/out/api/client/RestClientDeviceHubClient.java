package com.elioo.sample.vitalsign.adapter.out.api.client;

import java.time.Instant;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import com.elioo.sample.vitalsign.adapter.out.api.dto.DeviceHubVitalSignDto;

/** Sample fixture: built from the kit's RestClient.Builder, so it runs on the sized Reactor Netty pool (GUIDE §9). */
@Component
public class RestClientDeviceHubClient implements DeviceHubClient {

    private final RestClient restClient;

    public RestClientDeviceHubClient(RestClient.Builder builder,
                                     @Value("${sample.device-hub.base-url:http://localhost:9}") String baseUrl) {
        this.restClient = builder.baseUrl(baseUrl).build();
    }

    @Override
    public List<DeviceHubVitalSignDto> fetchSince(String patientId, Instant since) {
        List<DeviceHubVitalSignDto> readings = restClient.get()
                .uri(uri -> uri.path("/readings").queryParam("patientId", patientId).queryParam("since", since).build())
                .retrieve()
                .body(new ParameterizedTypeReference<List<DeviceHubVitalSignDto>>() { });
        return readings == null ? List.of() : readings;
    }
}
