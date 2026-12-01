package com.elioo.appointment.core.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.ServletWebRequest;

import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

/**
 * The caller a controller receives (GUIDE §6, decided: D4). Servlet only: Spring Security's
 * servlet chain authenticates a request without a token as an anonymous caller, which counts as
 * authenticated; it must never become a {@link Caller}.
 */
@DisplayName("CallerArgumentResolver")
class CallerArgumentResolverTest {

    private final CallerArgumentResolver resolver = new CallerArgumentResolver();
    private final ServletWebRequest request = new ServletWebRequest(new MockHttpServletRequest("GET", "/api/v1/things"));

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @SuppressWarnings("unused")
    private void handler(Caller caller, String other) {
    }

    private MethodParameter parameter(int index) throws Exception {
        return new MethodParameter(getClass().getDeclaredMethod("handler", Caller.class, String.class), index);
    }

    private Object resolve() throws Exception {
        return resolver.resolveArgument(parameter(0), null, request, null);
    }

    @Test
    @DisplayName("an authenticated caller becomes a Caller with its roles, without Spring's ROLE_ prefix")
    void authenticatedCallerIsResolved() throws Exception {
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                "user-a", null, AuthorityUtils.createAuthorityList("ROLE_DOCTOR", "SCOPE_read")));

        assertThat(resolver.supportsParameter(parameter(0))).isTrue();
        assertThat(resolver.supportsParameter(parameter(1))).isFalse();
        assertThat(resolve()).isEqualTo(new Caller("user-a", Set.of("DOCTOR")));
    }

    @Test
    @DisplayName("no authentication, or an anonymous one, is AUTH_REQUIRED, never a Caller")
    void anonymousIsAuthRequired() {
        assertThatThrownBy(this::resolve).isInstanceOf(AppException.class)
                .extracting(ex -> ((AppException) ex).getErrorCode()).isEqualTo(ErrorCode.AUTH_REQUIRED);

        SecurityContextHolder.getContext().setAuthentication(new AnonymousAuthenticationToken("key", "anonymousUser",
                AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS")));

        assertThatThrownBy(this::resolve).isInstanceOf(AppException.class)
                .extracting(ex -> ((AppException) ex).getErrorCode()).isEqualTo(ErrorCode.AUTH_REQUIRED);
    }
}
