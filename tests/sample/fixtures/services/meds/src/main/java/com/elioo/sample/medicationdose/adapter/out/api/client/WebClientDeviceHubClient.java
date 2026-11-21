package com.elioo.sample.medicationdose.adapter.out.api.client;

import java.time.Instant;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

import com.elioo.sample.medicationdose.adapter.out.api.dto.DeviceHubMedicationDoseDto;

import reactor.core.publisher.Flux;

/** Sample fixture. */
@Component
public class WebClientDeviceHubClient implements DeviceHubClient {

    private final WebClient webClient;

    public WebClientDeviceHubClient(WebClient.Builder builder,
                                    @Value("${sample.device-hub.base-url:http://localhost:9}") String baseUrl) {
        this.webClient = builder.baseUrl(baseUrl).build();
    }

    @Override
    public Flux<DeviceHubMedicationDoseDto> fetchSince(String patientId, Instant since) {
        return webClient.get()
                .uri(uri -> uri.path("/doses").queryParam("patientId", patientId).queryParam("since", since).build())
                .retrieve()
                .bodyToFlux(DeviceHubMedicationDoseDto.class);
    }
}
