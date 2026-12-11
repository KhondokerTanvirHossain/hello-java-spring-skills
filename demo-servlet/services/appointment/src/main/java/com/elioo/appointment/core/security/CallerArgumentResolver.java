package com.elioo.appointment.core.security;

import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.core.MethodParameter;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

/**
 * Turns the authenticated principal into a {@link Caller} (GUIDE §6): a controller method declares
 * a {@code Caller} parameter. Roles drop Spring's {@code ROLE_} prefix. The servlet chain marks a
 * request without a token as an anonymous caller, which Spring counts as authenticated; it is no
 * {@code Caller}: 401 {@code AUTH_REQUIRED}, as on the reactive stack.
 */
public class CallerArgumentResolver implements HandlerMethodArgumentResolver {

    private static final String ROLE_PREFIX = "ROLE_";

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return Caller.class.equals(parameter.getParameterType());
    }

    @Override
    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer mavContainer,
                                  NativeWebRequest webRequest, WebDataBinderFactory binderFactory) {
        Caller caller = currentOrNull();
        if (caller == null) {
            throw new AppException(ErrorCode.AUTH_REQUIRED);
        }
        return caller;
    }

    /**
     * The caller of the request on this thread, or {@code null} when there is none (no token, or
     * Spring's anonymous caller). For kit code that runs before the handler, such as the route
     * gate; a controller declares a {@code Caller} parameter instead.
     */
    public static Caller currentOrNull() {
        Authentication authentication = SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return null;
        }
        // The caller the request's filter built, with X-Subject-Ref applied; outside a request, the token's own.
        RequestAttributes request = RequestContextHolder.getRequestAttributes();
        if (request != null && request.getAttribute(CallerContextFilter.CALLER_ATTRIBUTE, RequestAttributes.SCOPE_REQUEST)
                instanceof Caller built) {
            return built;
        }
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
