package com.elioo.sample.vitalsign.application.service;

import jakarta.servlet.http.HttpServletRequest;

/** Violation: an application class that reads the servlet request instead of taking a DTO and the Caller. */
public final class RequestPeek {

    private RequestPeek() {
    }

    public static String userAgent(HttpServletRequest request) {
        return request.getHeader("User-Agent");
    }
}
