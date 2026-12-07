package com.elioo.gateway.auth.keycloak;

import java.util.Map;
import java.util.Optional;

import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.web.server.WebSessionServerOAuth2AuthorizedClientRepository;
import org.springframework.session.ReactiveSessionRepository;
import org.springframework.session.Session;

import reactor.core.publisher.Mono;

/**
 * Reads a session as Redis holds it now, not the request's own copy, which was read before another request
 * (on this replica or another) refreshed its tokens. The one place the gateway reads a session by id
 * (check_hygiene names this file as its exception).
 */
final class SessionReads {

    /** Where {@link WebSessionServerOAuth2AuthorizedClientRepository} keeps the clients: a map by registration id. */
    static final String AUTHORIZED_CLIENTS =
            WebSessionServerOAuth2AuthorizedClientRepository.class.getName() + ".AUTHORIZED_CLIENTS";

    private final ReactiveSessionRepository<? extends Session> sessions;

    SessionReads(ReactiveSessionRepository<? extends Session> sessions) {
        this.sessions = sessions;
    }

    /**
     * The authorized client of {@code registrationId} in the session as stored now; empty when the session
     * holds none, or is gone (ended, or expired).
     */
    Mono<Optional<OAuth2AuthorizedClient>> authorizedClient(String sessionId, String registrationId) {
        return sessions.findById(sessionId)
                .map(session -> clientOf(session, registrationId))
                .defaultIfEmpty(Optional.empty());
    }

    private static Optional<OAuth2AuthorizedClient> clientOf(Session session, String registrationId) {
        Map<String, OAuth2AuthorizedClient> clients = session.getAttribute(AUTHORIZED_CLIENTS);
        return clients == null ? Optional.empty() : Optional.ofNullable(clients.get(registrationId));
    }
}
