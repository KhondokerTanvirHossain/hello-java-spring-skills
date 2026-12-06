package com.elioo.appointment.core.security;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import jakarta.servlet.FilterChain;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;

import com.elioo.appointment.core.filters.MDCKeys;

import io.micrometer.tracing.BaggageInScope;
import io.micrometer.tracing.Tracer;

/**
 * The caller's {@code userId} baggage after the security chain (GUIDE §7, accepted: P42): the
 * token's subject is the baggage while the rest of the request runs, and its scope is closed
 * afterwards, whatever the request did; an anonymous or unauthenticated caller puts none.
 */
@DisplayName("CallerBaggageFilter")
class CallerBaggageFilterTest {

    private static final SecurityProperties PROPERTIES = new SecurityProperties(null, null, "roles", null, null, null);
    private static final ObjectProvider<Tracer> NO_TRACER = new StaticListableBeanFactory().getBeanProvider(Tracer.class);

    private final Tracer tracer = mock(Tracer.class);
    private final BaggageInScope baggage = mock(BaggageInScope.class);
    private final CallerBaggageFilter filter =
            new CallerBaggageFilter(new StaticListableBeanFactory(Map.of("tracer", tracer)).getBeanProvider(Tracer.class), PROPERTIES);
    private final FilterChain chain = mock(FilterChain.class);

    @BeforeEach
    void baggageScope() {
        when(tracer.createBaggageInScope(MDCKeys.USER_ID, "user-a")).thenReturn(baggage);
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private static void authenticate(Authentication authentication) {
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    private void run(CallerBaggageFilter filter, FilterChain chain) throws Exception {
        filter.doFilter(new MockHttpServletRequest("GET", "/api/v1/things"), new MockHttpServletResponse(), chain);
    }

    @Test
    @DisplayName("puts the subject in baggage before the rest of the request runs, and closes the scope after it")
    void putsTheSubjectInBaggageForTheRequest() throws Exception {
        authenticate(UsernamePasswordAuthenticationToken.authenticated("user-a", null, List.of()));

        run(filter, chain);

        InOrder order = inOrder(tracer, chain, baggage);
        order.verify(tracer).createBaggageInScope(MDCKeys.USER_ID, "user-a");
        order.verify(chain).doFilter(any(), any());
        order.verify(baggage).close();
    }

    @Test
    @DisplayName("closes the baggage scope when the request throws")
    void closesTheBaggageScopeWhenTheRequestThrows() {
        authenticate(UsernamePasswordAuthenticationToken.authenticated("user-a", null, List.of()));
        FilterChain failing = (request, response) -> {
            throw new IllegalStateException("boom");
        };

        assertThatThrownBy(() -> run(filter, failing)).isInstanceOf(IllegalStateException.class);

        verify(baggage).close();
    }

    @Test
    @DisplayName("an anonymous caller, an unauthenticated token or no authentication puts no baggage")
    void noCallerNoBaggage() throws Exception {
        run(filter, chain);
        authenticate(UsernamePasswordAuthenticationToken.unauthenticated("user-b", null));
        run(filter, chain);
        authenticate(new AnonymousAuthenticationToken("key", "anonymousUser",
                AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS")));
        run(filter, chain);

        verifyNoInteractions(tracer);
        verify(chain, times(3)).doFilter(any(), any());
    }

    @Test
    @DisplayName("without a tracer (a slice test) the request runs with no baggage")
    void withoutATracerTheRequestRuns() throws Exception {
        authenticate(UsernamePasswordAuthenticationToken.authenticated("user-a", null, List.of()));

        run(new CallerBaggageFilter(NO_TRACER, PROPERTIES), chain);

        verify(chain).doFilter(any(), any());
    }
}
