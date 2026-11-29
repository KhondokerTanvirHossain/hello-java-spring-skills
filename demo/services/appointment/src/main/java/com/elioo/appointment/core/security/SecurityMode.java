package com.elioo.appointment.core.security;

/**
 * How a service learns who is calling (GUIDE §6, decided: D4). Set with {@code elioo.security.mode}.
 */
public enum SecurityMode {

    /** Demos and PoCs on a network nobody else reaches: identity from a header the gateway sets. */
    TRUST_GATEWAY,

    /** The production default: every request carries a JWT the service verifies itself. */
    STANDARD,

    /** Standard plus a revocation check on every request, for payments, admin and exports. */
    STRICT
}
