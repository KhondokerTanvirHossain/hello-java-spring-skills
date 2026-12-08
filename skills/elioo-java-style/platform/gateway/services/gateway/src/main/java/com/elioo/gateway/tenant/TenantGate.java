package com.elioo.gateway.tenant;

import java.util.Optional;

import org.springframework.web.server.ServerWebExchange;

import com.elioo.gateway.auth.TokenVerdict;

import reactor.core.publisher.Mono;

/** The gate in front of tenant routes, asked after every active token verdict. */
public interface TenantGate {

    /** Tenancy off: every request is admitted with no tenant. */
    TenantGate OFF = (exchange, active) -> Mono.just(Admit.NONE);

    /** Judges one request whose token is active. An error here is the gateway's, not the caller's. */
    Mono<GateAnswer> decide(ServerWebExchange exchange, TokenVerdict.Active active);

    /** Either the request is admitted (with or without a tenant) or it is refused. */
    sealed interface GateAnswer permits Admit, TenantDecision.Refuse {
    }

    /** The request is admitted; {@code tenant} and {@code subjectRef} are empty when there is none. */
    record Admit(TenantRecord tenant, Optional<String> subjectRef) implements GateAnswer {
        public static final Admit NONE = new Admit(null, Optional.empty());
    }
}
