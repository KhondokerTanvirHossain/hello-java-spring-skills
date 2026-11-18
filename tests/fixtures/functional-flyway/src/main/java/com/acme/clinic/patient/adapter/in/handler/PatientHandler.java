package com.acme.clinic.patient.adapter.in.handler;

import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

@Component
@Slf4j
public class PatientHandler {

    public Mono<ServerResponse> search(ServerRequest request) {
        log.debug("GET patients/search");
        return ServerResponse.ok().bodyValue(java.util.List.of());
    }

    public Mono<ServerResponse> getOne(ServerRequest request) {
        log.debug("GET patients/{id}");
        return ServerResponse.notFound().build();
    }
}
