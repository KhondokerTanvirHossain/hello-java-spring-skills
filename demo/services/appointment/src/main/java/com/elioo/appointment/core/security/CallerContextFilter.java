package com.elioo.appointment.core.security;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.elioo.appointment.core.filters.MDCKeys;

import reactor.core.publisher.Mono;
import reactor.util.context.Context;

/**
 * Puts the authenticated caller's id into the Reactor context as {@code userId}, so every log
 * line after authentication carries it without anyone writing it (GUIDE §7, decided: D17). Runs in
 * the security chain, right after authentication. The id is the token's subject, logged as it
 * is: the issuer must use an opaque id there. A subject that is an email, a username or a phone
 * number (or a trust-gateway header holding one) puts personal data on every line; nothing here
 * can tell the difference.
 */
public class CallerContextFilter implements WebFilter {

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        return ReactiveSecurityContextHolder.getContext()
            .map(SecurityContext::getAuthentication)
            .filter(authentication -> authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken))
            .map(Authentication::getName)
            .flatMap(userId -> chain.filter(exchange).contextWrite(Context.of(MDCKeys.USER_ID, userId)).thenReturn(true))
            .switchIfEmpty(Mono.defer(() -> chain.filter(exchange).thenReturn(false)))
            .then();
    }
}
