package com.elioo.appointment.core.security;

import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.core.MethodParameter;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.reactive.BindingContext;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.result.method.HandlerMethodArgumentResolver;
import org.springframework.web.server.ServerWebExchange;

import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

import reactor.core.publisher.Mono;

/**
 * Turns the authenticated principal into a {@link Caller} (GUIDE §6): a controller method declares
 * a {@code Caller} parameter; a functional handler calls {@link #from(ServerRequest)}. Roles drop
 * Spring's {@code ROLE_} prefix.
 */
public class CallerArgumentResolver implements HandlerMethodArgumentResolver {

    private static final String ROLE_PREFIX = "ROLE_";

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return Caller.class.equals(parameter.getParameterType());
    }

    @Override
    public Mono<Object> resolveArgument(MethodParameter parameter, BindingContext bindingContext,
                                        ServerWebExchange exchange) {
        Caller recorded = CallerContextFilter.callerOf(exchange);
        if (recorded != null) {
            return Mono.just(recorded);
        }
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(Authentication::isAuthenticated)
                .map(CallerArgumentResolver::toCaller)
                .switchIfEmpty(Mono.error(() -> new AppException(ErrorCode.AUTH_REQUIRED)))
                .cast(Object.class);
    }

    /** The caller of a functional request. */
    public static Mono<Caller> from(ServerRequest request) {
        Caller recorded = CallerContextFilter.callerOf(request.exchange());
        if (recorded != null) {
            return Mono.just(recorded);
        }
        return request.principal()
                .cast(Authentication.class)
                .map(CallerArgumentResolver::toCaller)
                .switchIfEmpty(Mono.error(() -> new AppException(ErrorCode.AUTH_REQUIRED)));
    }

    /** The caller an authentication stands for; for kit code outside the controllers (the audit trail). */
    public static Caller callerOf(Authentication authentication) {
        return toCaller(authentication);
    }

    static Caller toCaller(Authentication authentication) {
        Set<String> roles = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .filter(authority -> authority != null && authority.startsWith(ROLE_PREFIX))
                .map(authority -> authority.substring(ROLE_PREFIX.length()))
                .collect(Collectors.toUnmodifiableSet());
        String tenantId = authentication instanceof TenantJwtAuthenticationToken tenant ? tenant.tenantId() : null;
        return new Caller(authentication.getName(), roles, tenantId);
    }
}
