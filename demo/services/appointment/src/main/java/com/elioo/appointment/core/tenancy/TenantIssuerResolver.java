package com.elioo.appointment.core.tenancy;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.authentication.ReactiveAuthenticationManagerResolver;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoderFactory;
import org.springframework.security.oauth2.server.resource.authentication.JwtIssuerReactiveAuthenticationManagerResolver;
import org.springframework.security.oauth2.server.resource.authentication.JwtReactiveAuthenticationManager;
import org.springframework.security.oauth2.server.resource.authentication.ReactiveJwtAuthenticationConverterAdapter;
import org.springframework.web.server.ServerWebExchange;

import com.elioo.appointment.core.security.CodedAuthenticationException;
import com.elioo.appointment.core.validation.ErrorCode;

import reactor.core.publisher.Mono;

/**
 * Verifies each token against the keys of its own issuer (P51, R3): the issuer is read from the token, then asked of
 * {@link TenantIssuers}. A trusted issuer gets a manager, built once, whose decoder comes from the
 * {@link ReactiveJwtDecoderFactory} and whose result is the kit's own authentication (the roles, the tenant claims). A
 * pending issuer (a realm no directory record names yet) gets a manager that refuses with {@code TENANT_NOT_READY}
 * without any decoder having been built, so a caller cannot make the service fetch keys from an address it has not
 * been told about. Any other issuer is an invalid issuer: 401.
 */
public final class TenantIssuerResolver implements ReactiveAuthenticationManagerResolver<ServerWebExchange> {

    private static final ReactiveAuthenticationManager NOT_READY = authentication ->
            Mono.error(new CodedAuthenticationException(ErrorCode.TENANT_NOT_READY));

    private final Map<String, ReactiveAuthenticationManager> managers = new ConcurrentHashMap<>();
    private final JwtIssuerReactiveAuthenticationManagerResolver delegate;

    public TenantIssuerResolver(TenantIssuers issuers, ReactiveJwtDecoderFactory<String> decoders,
            Converter<Jwt, AbstractAuthenticationToken> toAuthentication) {
        this.delegate = new JwtIssuerReactiveAuthenticationManagerResolver(issuer -> {
            if (issuers.trusted(issuer)) {
                return Mono.just(managerOf(issuer, decoders, toAuthentication));
            }
            return issuers.pending(issuer) ? Mono.just(NOT_READY) : Mono.empty();
        });
    }

    /** The manager of a trusted issuer, built on first use; a factory failure is a service error (503) and is not kept. */
    private ReactiveAuthenticationManager managerOf(String issuer, ReactiveJwtDecoderFactory<String> decoders,
            Converter<Jwt, AbstractAuthenticationToken> toAuthentication) {
        ReactiveAuthenticationManager known = managers.get(issuer);
        if (known != null) {
            return known;
        }
        ReactiveJwtDecoder decoder;
        try {
            decoder = decoders.createDecoder(issuer);
        } catch (RuntimeException e) {
            throw new AuthenticationServiceException("The issuer cannot be reached", e);
        }
        return managers.computeIfAbsent(issuer, trusted -> manager(decoder, toAuthentication));
    }

    @Override
    public Mono<ReactiveAuthenticationManager> resolve(ServerWebExchange exchange) {
        return delegate.resolve(exchange);
    }

    private static ReactiveAuthenticationManager manager(ReactiveJwtDecoder decoder,
            Converter<Jwt, AbstractAuthenticationToken> toAuthentication) {
        JwtReactiveAuthenticationManager manager = new JwtReactiveAuthenticationManager(unreachableIsServiceError(decoder));
        manager.setJwtAuthenticationConverter(new ReactiveJwtAuthenticationConverterAdapter(toAuthentication));
        return manager;
    }

    /**
     * An issuer whose keys cannot be fetched is ours to answer (503), not a 500 and not a 401 that sends a client
     * into a re-login loop: as a {@link JwtException} Spring's manager makes it an authentication service error.
     */
    private static ReactiveJwtDecoder unreachableIsServiceError(ReactiveJwtDecoder decoder) {
        return token -> decoder.decode(token)
                .onErrorMap(error -> !(error instanceof JwtException), error -> new JwtException("The issuer cannot be reached", error));
    }
}
