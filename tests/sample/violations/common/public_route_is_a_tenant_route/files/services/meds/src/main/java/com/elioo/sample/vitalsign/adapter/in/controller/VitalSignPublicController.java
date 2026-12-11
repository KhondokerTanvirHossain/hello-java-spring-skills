package com.elioo.sample.vitalsign.adapter.in.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Violation (P51, R4): a public route is a tenant route (the default /api/**), but it has no token, so no tenant. */
@RestController
@RequestMapping("/api/v1/meds/public")
public class VitalSignPublicController {

    @GetMapping("/ping")
    public String ping() {
        return "pong";
    }
}
