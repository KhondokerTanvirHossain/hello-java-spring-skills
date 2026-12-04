package com.elioo.appointment.core.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import jakarta.servlet.FilterChain;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;

import com.elioo.appointment.core.filters.HeaderNames;
import com.elioo.appointment.core.filters.MDCKeys;
import com.elioo.appointment.core.filters.UserIdBaggage;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.tracing.BaggageInScope;
import io.micrometer.tracing.Tracer;

/**
 * The caller on every line after authentication (GUIDE §7, decided: D17): {@code userId} is in the
 * MDC while the chain runs, and gone afterwards, whatever the chain did. Each request has its own
 * virtual thread, so a missing removal would not show in an integration test; it shows here. The
 * subject is also the request's {@code userId} baggage while the chain runs, and a caller's
 * baggage that claims another {@code userId} is one WARN, never a value (accepted: P42).
 */
@DisplayName("CallerContextFilter")
class CallerContextFilterTest {

    private static final ObjectProvider<Tracer> NO_TRACER = new StaticListableBeanFactory().getBeanProvider(Tracer.class);

    private final Tracer tracer = mock(Tracer.class);
    private final BaggageInScope baggage = mock(BaggageInScope.class);
    private final CallerContextFilter filter =
            new CallerContextFilter(new StaticListableBeanFactory(Map.of("tracer", tracer)).getBeanProvider(Tracer.class));
    private final List<String> seen = new ArrayList<>();
    private final FilterChain recordUserId = (request, response) -> seen.add(MDC.get(MDCKeys.USER_ID));

    private final Logger filterLog = (Logger) LoggerFactory.getLogger(CallerContextFilter.class);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

    @BeforeEach
    void capture() {
        when(tracer.createBaggageInScope(MDCKeys.USER_ID, "user-a")).thenReturn(baggage);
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
    @DisplayName("puts the subject in baggage before the chain runs, and closes the baggage scope after it")
    void putsTheSubjectInBaggageForTheChain() throws Exception {
        authenticate(UsernamePasswordAuthenticationToken.authenticated("user-a", null, List.of()));
        FilterChain chain = mock(FilterChain.class);

        run(chain);

        InOrder order = inOrder(tracer, chain, baggage);
        order.verify(tracer).createBaggageInScope(MDCKeys.USER_ID, "user-a");
        order.verify(chain).doFilter(any(), any());
        order.verify(baggage).close();
    }

    @Test
    @DisplayName("closes the baggage scope when the chain throws")
    void closesTheBaggageScopeWhenTheChainThrows() {
        authenticate(UsernamePasswordAuthenticationToken.authenticated("user-a", null, List.of()));
        FilterChain failing = (request, response) -> {
            throw new IllegalStateException("boom");
        };

        assertThatThrownBy(() -> run(failing)).isInstanceOf(IllegalStateException.class);

        verify(baggage).close();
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
        verify(tracer).createBaggageInScope(MDCKeys.USER_ID, "user-a");
    }

    @Test
    @DisplayName("a caller's baggage with the same userId is no warning")
    void noWarningWhenBaggageMatches() throws Exception {
        authenticate(UsernamePasswordAuthenticationToken.authenticated("user-a", null, List.of()));

        run(filter, "userId=user-a", recordUserId);

        assertThat(seen).containsExactly("user-a");
        assertThat(warnings()).isEmpty();
    }

    @Test
    @DisplayName("without a tracer (a slice test) the caller is only in the MDC")
    void withoutATracerOnlyTheMdc() throws Exception {
        authenticate(UsernamePasswordAuthenticationToken.authenticated("user-a", null, List.of()));

        run(new CallerContextFilter(NO_TRACER), null, recordUserId);

        assertThat(seen).containsExactly("user-a");
        assertThat(MDC.get(MDCKeys.USER_ID)).isNull();
        verify(tracer, never()).createBaggageInScope(anyString(), anyString());
    }
}
