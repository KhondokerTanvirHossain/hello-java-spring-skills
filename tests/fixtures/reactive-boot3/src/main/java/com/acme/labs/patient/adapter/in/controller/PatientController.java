package com.acme.labs.patient.adapter.in.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/** The gateway verifies the token and sets x-patient-id; this service trusts it. */
@RestController
@RequestMapping("/api/v1/labs/patient")
public class PatientController {

    @GetMapping("/me")
    public Mono<Map<String, String>> me(@RequestHeader("x-patient-id") String patientId) {
        return Mono.just(Map.of("patientId", patientId));
    }
}
