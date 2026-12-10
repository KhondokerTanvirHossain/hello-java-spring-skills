package com.elioo.appointment.core.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;

import jakarta.servlet.FilterChain;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import com.elioo.appointment.core.filters.HeaderNames;
import com.elioo.appointment.core.filters.MDCKeys;
import com.elioo.appointment.core.filters.UserIdBaggage;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * The caller on every line after authentication (GUIDE §7, decided: D17): {@code userId} is in the
 * MDC while the chain runs, and gone afterwards, whatever the chain did. Each request has its own
 * virtual thread, so a missing removal would not show in an integration test; it shows here. A
 * caller's baggage that claims another {@code userId} is one WARN, never a value (accepted: P42);
 * the subject's own baggage is {@code CallerBaggageFilterTest}'s.
 */
@DisplayName("CallerContextFilter")
class CallerContextFilterTest {

    private final CallerContextFilter filter = new CallerContextFilter(new SecurityProperties(null, null, "roles", null, null, null), null);
    private final List<String> seen = new ArrayList<>();
    private final FilterChain recordUserId = (request, response) -> seen.add(MDC.get(MDCKeys.USER_ID));

    private final Logger filterLog = (Logger) LoggerFactory.getLogger(CallerContextFilter.class);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

    @BeforeEach
    void capture() {
        logged.start();
        filterLog.addAppender(logged);
    }

    @AfterEach
    void clear() {
        filterLog.detachAppender(logged);
        SecurityContextHolder.clearContext();
        MDC.clear();
    }

    private static void authenticate(Authentication authentication) {
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    private void run(FilterChain chain) throws Exception {
        run(filter, null, chain);
    }

    private static void run(CallerContextFilter filter, String baggageHeader, FilterChain chain) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/things");
        if (baggageHeader != null) {
            request.addHeader(HeaderNames.BAGGAGE, baggageHeader);
        }
        filter.doFilter(request, new MockHttpServletResponse(), chain);
    }

    private List<ILoggingEvent> warnings() {
        return logged.list.stream().filter(event -> event.getLevel() == Level.WARN).toList();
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

    @Test
    @DisplayName("a caller's baggage with another userId is one WARN without either value; the token wins")
    void warnsOnceWhenBaggageDiffers() throws Exception {
        authenticate(UsernamePasswordAuthenticationToken.authenticated("user-a", null, List.of()));

        run(filter, "userId=other", recordUserId);

        assertThat(seen).containsExactly("user-a");
        assertThat(warnings()).singleElement()
                .satisfies(event -> assertThat(event.getFormattedMessage()).isEqualTo(UserIdBaggage.WARNING));
        assertThat(logged.list).isNotEmpty()
                .noneSatisfy(event -> assertThat(event.getFormattedMessage()).contains("other"));
    }

    @Test
    @DisplayName("a caller's baggage with the same userId is no warning")
    void noWarningWhenBaggageMatches() throws Exception {
        authenticate(UsernamePasswordAuthenticationToken.authenticated("user-a", null, List.of()));

        run(filter, "userId=user-a", recordUserId);

        assertThat(seen).containsExactly("user-a");
        assertThat(warnings()).isEmpty();
    }

    private static JwtAuthenticationToken jwtOf(String subject, String... authorities) {
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").subject(subject).build();
        return new JwtAuthenticationToken(jwt, AuthorityUtils.createAuthorityList(authorities), subject);
    }

    @Test
    @DisplayName("a service token keeps the userId its baggage names: in the MDC, and no warning")
    void serviceTokenKeepsTheBaggageUserId() throws Exception {
        authenticate(jwtOf("svc-1", "ROLE_INTERNAL-SERVICE"));

        run(filter, "userId=u-1", recordUserId);

        assertThat(seen).containsExactly("u-1");
        assertThat(warnings()).isEmpty();
    }

    @Test
    @DisplayName("a service token with no baggage logs its own subject (today's behaviour, kept)")
    void serviceTokenWithoutBaggageLogsItsSubject() throws Exception {
        authenticate(jwtOf("svc-1", "ROLE_INTERNAL-SERVICE"));

        run(recordUserId);

        assertThat(seen).containsExactly("svc-1");
    }

    @Test
    @DisplayName("a user token holding another role is no service token: the subject wins, with one WARN")
    void userTokenIsNotAServiceToken() throws Exception {
        authenticate(jwtOf("u-2", "ROLE_DOCTOR"));

        run(filter, "userId=u-1", recordUserId);

        assertThat(seen).containsExactly("u-2");
        assertThat(warnings()).hasSize(1);
    }

    @Test
    @DisplayName("the service role is only read from a verified JWT: the same authority on another kind of authentication is no service")
    void serviceRoleNeedsAJwt() throws Exception {
        authenticate(UsernamePasswordAuthenticationToken.authenticated("svc-1", null,
                AuthorityUtils.createAuthorityList("ROLE_INTERNAL-SERVICE")));

        run(filter, "userId=u-1", recordUserId);

        assertThat(seen).containsExactly("svc-1");
        assertThat(warnings()).hasSize(1);
    }
}
