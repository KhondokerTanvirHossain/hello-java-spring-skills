package com.elioo.appointment.core.flags;

/** What the route gate does with a request (P41, spec §4); decided by {@link RouteGateRule}. */
public enum RouteDecision {

    /** The route answers normally. */
    ALLOW,

    /** An {@code @Unreleased} route whose flag is not on: answered exactly like a route that does not exist (404 {@code HTTP_404}). */
    UNRELEASED,

    /** A released route whose flag is off: 503 {@code FEATURE_DISABLED}. */
    DISABLED
}
