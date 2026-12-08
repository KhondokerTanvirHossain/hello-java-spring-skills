package com.elioo.gateway.tenant;

import java.util.Optional;

/** The gate in front of tenant routes. Only its answer types so far. */
public interface TenantGate {

    /** Either the request is admitted (with or without a tenant) or it is refused. */
    sealed interface GateAnswer permits Admit, TenantDecision.Refuse {
    }

    /** The request is admitted; {@code tenant} and {@code subjectRef} are empty when there is none. */
    record Admit(TenantRecord tenant, Optional<String> subjectRef) implements GateAnswer {
        public static final Admit NONE = new Admit(null, Optional.empty());
    }
}
