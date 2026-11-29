package com.elioo.appointment.core.security;

import org.springframework.security.oauth2.jwt.Jwt;

import reactor.core.publisher.Mono;

/**
 * Strict mode's revocation check (GUIDE §6, decided: D4). The service provides the bean, for
 * example a lookup of the token's id in the cache the gateway fills when a session is revoked.
 * In strict mode the app refuses to start without one.
 */
public interface TokenRevocationCheck {

    Mono<Boolean> isRevoked(Jwt jwt);
}
