package com.elioo.gateway.limit;

import java.time.Duration;

/** One bucket's answer. {@code failedOpen}: Redis did not answer in time, so the request was let through. */
public record RateDecision(boolean allowed, Duration retryAfter, boolean failedOpen) {
}
