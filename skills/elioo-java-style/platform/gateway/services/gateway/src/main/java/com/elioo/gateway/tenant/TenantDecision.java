package com.elioo.gateway.tenant;

import java.time.Duration;

import com.elioo.gateway.core.validation.ErrorCode;

/** What the resolver decides for one request on a tenant route group. */
public sealed interface TenantDecision {

    /** The request goes on with this tenant; {@code clientToken} is true for an {@code api-client} token. */
    record Pass(TenantRecord tenant, boolean clientToken) implements TenantDecision {
    }

    /** The request is refused. {@code retryAfter} is null when none; {@code reason} is a fixed word for the metric. */
    record Refuse(ErrorCode code, Duration retryAfter, String reason)
            implements TenantDecision, TenantGate.GateAnswer {
    }
}
