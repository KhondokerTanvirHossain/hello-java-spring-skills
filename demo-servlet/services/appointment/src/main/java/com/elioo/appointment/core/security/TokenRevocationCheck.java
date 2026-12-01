package com.elioo.appointment.core.security;

import org.springframework.security.oauth2.jwt.Jwt;

/**
 * Strict mode's revocation check (GUIDE §6, decided: D4). The service provides the bean, for
 * example a lookup of the token's id in the cache the gateway fills when a session is revoked.
 * In strict mode the app refuses to start without one. It runs on the request's own thread: a
 * failure (the store unreachable) is thrown, and the security chain answers 503.
 */
public interface TokenRevocationCheck {

    boolean isRevoked(Jwt jwt);
}
