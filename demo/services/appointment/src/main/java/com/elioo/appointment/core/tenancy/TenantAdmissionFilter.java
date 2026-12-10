package com.elioo.appointment.core.tenancy;

import java.util.Optional;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.security.CallerContextFilter;
import com.elioo.appointment.core.security.SecurityErrorWriter;
import com.elioo.appointment.core.security.SecurityProperties;
import com.elioo.appointment.core.security.TenantContext;
import com.elioo.appointment.core.security.TenantJwtAuthenticationToken;
import com.elioo.appointment.core.validation.ErrorCode;

import reactor.core.publisher.Mono;

/**
 * Admits the request's tenant, or refuses the request (P51, R3, R5): in the security chain right after
 * {@link CallerContextFilter}, so the caller it recorded is the one admitted. On a tenant route it asks
 * {@link TenantAdmission}; admitted, it binds {@link TenantContext} in the Reactor context of the rest of the chain.
 * On a platform route it binds nothing, whoever the caller is. Not a bean: the chain adds it
 * ({@code TenantAdmissionConfig}).
 */
public class TenantAdmissionFilter implements WebFilter {

    private final TenantAdmission admission;
    private final TenancyProperties properties;
    private final String serviceAuthority;
    private final SecurityErrorWriter errorWriter;

    public TenantAdmissionFilter(TenantAdmission admission, TenancyProperties properties, SecurityProperties security,
            SecurityErrorWriter errorWriter) {
        this.admission = admission;
        this.properties = properties;
        this.serviceAuthority = security.serviceAuthority();
        this.errorWriter = errorWriter;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        if (!properties.isTenantRoute(path) || properties.isPlatformRoute(path)) {
            return chain.filter(exchange);
        }
        return ReactiveSecurityContextHolder.getContext()
                .map(context -> Optional.ofNullable(context.getAuthentication()))
                .defaultIfEmpty(Optional.empty())
                .flatMap(authentication -> {
                    Caller caller = CallerContextFilter.callerOf(exchange);
                    Optional<ErrorCode> refusal = admission.check(caller, modeOf(authentication.orElse(null)),
                            issuerOf(authentication.orElse(null)), isService(authentication.orElse(null)));
                    return refusal.isPresent()
                            ? errorWriter.write(exchange, refusal.get())
                            : chain.filter(exchange).contextWrite(TenantContext.with(caller.tenantId()));
                });
    }

    private static String modeOf(Authentication authentication) {
        return authentication instanceof TenantJwtAuthenticationToken tenant ? tenant.tenantMode() : null;
    }

    private static String issuerOf(Authentication authentication) {
        return authentication instanceof JwtAuthenticationToken jwt ? jwt.getToken().getClaimAsString(JwtClaimNames.ISS) : null;
    }

    private boolean isService(Authentication authentication) {
        return authentication instanceof JwtAuthenticationToken
                && authentication.getAuthorities().stream().anyMatch(role -> serviceAuthority.equals(role.getAuthority()));
    }
}
