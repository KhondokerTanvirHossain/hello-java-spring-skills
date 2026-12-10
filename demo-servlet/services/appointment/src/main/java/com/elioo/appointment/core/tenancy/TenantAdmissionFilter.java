package com.elioo.appointment.core.tenancy;

import java.io.IOException;
import java.util.Optional;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.security.CallerContextFilter;
import com.elioo.appointment.core.security.SecurityErrorWriter;
import com.elioo.appointment.core.security.SecurityProperties;
import com.elioo.appointment.core.security.TenantContext;
import com.elioo.appointment.core.security.TenantJwtAuthenticationToken;
import com.elioo.appointment.core.validation.ErrorCode;

/**
 * Admits the request's tenant, or refuses the request (P51, R3, R5): in the security chain right after
 * {@link CallerContextFilter}, so the caller it recorded is the one admitted. On a tenant route it asks
 * {@link TenantAdmission}; admitted, it binds {@link TenantContext} for the rest of the chain and closes the binding
 * in {@code finally}, so a pooled thread never carries a tenant to the next request. On a platform route it
 * binds nothing, whoever the caller is. Not a bean, or the servlet container would run it a second time outside the chain.
 */
public class TenantAdmissionFilter extends OncePerRequestFilter {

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
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (!properties.isTenantRoute(path) || properties.isPlatformRoute(path)) {
            chain.doFilter(request, response);
            return;
        }
        Authentication authentication = SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication();
        Caller caller = request.getAttribute(CallerContextFilter.CALLER_ATTRIBUTE) instanceof Caller recorded ? recorded : null;
        String mode = authentication instanceof TenantJwtAuthenticationToken tenant ? tenant.tenantMode() : null;
        String issuer = authentication instanceof JwtAuthenticationToken jwt ? jwt.getToken().getClaimAsString(JwtClaimNames.ISS) : null;
        boolean service = authentication instanceof JwtAuthenticationToken
                && authentication.getAuthorities().stream().anyMatch(role -> serviceAuthority.equals(role.getAuthority()));
        Optional<ErrorCode> refusal = admission.check(caller, mode, issuer, service);
        if (refusal.isPresent()) {
            errorWriter.write(request, response, refusal.get());
            return;
        }
        try (TenantContext.Scope scope = TenantContext.open(caller.tenantId())) {
            chain.doFilter(request, response);
        }
    }
}
