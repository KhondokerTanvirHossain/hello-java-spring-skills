package com.elioo.gateway.activity;

/** The app build and the platform a request came from; either is null when the {@code User-Agent} did not say. */
public record ClientAgent(String appVersion, String platform) {
}
