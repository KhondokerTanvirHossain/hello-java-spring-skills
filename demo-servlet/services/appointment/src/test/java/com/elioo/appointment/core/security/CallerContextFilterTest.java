package com.elioo.appointment.core.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;

import jakarta.servlet.FilterChain;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;

import com.elioo.appointment.core.filters.MDCKeys;

/**
 * The caller on every line after authentication (GUIDE §7, decided: D17): {@code userId} is in the
 * MDC while the chain runs, and gone afterwards, whatever the chain did. Each request has its own
 * virtual thread, so a missing removal would not show in an integration test; it shows here.
 */
@DisplayName("CallerContextFilter")
class CallerContextFilterTest {

    private final CallerContextFilter filter = new CallerContextFilter();
    private final List<String> seen = new ArrayList<>();
    private final FilterChain recordUserId = (request, response) -> seen.add(MDC.get(MDCKeys.USER_ID));

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
        MDC.clear();
    }

    private static void authenticate(Authentication authentication) {
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    private void run(FilterChain chain) throws Exception {
        filter.doFilter(new MockHttpServletRequest("GET", "/api/v1/things"), new MockHttpServletResponse(), chain);
    }

    @Test
    @DisplayName("puts an authenticated caller's id in the MDC for the chain and removes it after")
    void userIdDuringTheChainOnly() throws Exception {
        authenticate(UsernamePasswordAuthenticationToken.authenticated("user-a", null, List.of()));

        run(recordUserId);

        assertThat(seen).containsExactly("user-a");
        assertThat(MDC.get(MDCKeys.USER_ID)).isNull();
    }

    @Test
    @DisplayName("removes the caller's id when the chain throws")
    void userIdRemovedWhenTheChainThrows() {
        authenticate(UsernamePasswordAuthenticationToken.authenticated("user-a", null, List.of()));
        FilterChain failing = (request, response) -> {
            throw new IllegalStateException("boom");
        };

        assertThatThrownBy(() -> run(failing)).isInstanceOf(IllegalStateException.class);

        assertThat(MDC.get(MDCKeys.USER_ID)).isNull();
    }

    @Test
    @DisplayName("never puts an anonymous caller")
    void anonymousIsNotPut() throws Exception {
        authenticate(new AnonymousAuthenticationToken("key", "anonymousUser",
                AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS")));

        run(recordUserId);

        assertThat(seen).containsExactly((String) null);
    }

    @Test
    @DisplayName("never puts anything without authentication, nor for a token not yet authenticated")
    void unauthenticatedIsNotPut() throws Exception {
        run(recordUserId);
        authenticate(UsernamePasswordAuthenticationToken.unauthenticated("user-b", null));
        run(recordUserId);

        assertThat(seen).containsExactly(null, null);
    }
}
