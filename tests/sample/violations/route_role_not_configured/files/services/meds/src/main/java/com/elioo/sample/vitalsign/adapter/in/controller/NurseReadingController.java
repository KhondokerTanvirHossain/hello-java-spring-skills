package com.elioo.sample.vitalsign.adapter.in.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

/** Violation: a route under the role segment "nurse", which elioo.security.roles does not list (accepted: P20). */
@RestController
@RequestMapping("/api/v1/meds/nurse/readings")
public class NurseReadingController {

    @GetMapping
    public Mono<String> list() {
        return Mono.just("[]");
    }
}
