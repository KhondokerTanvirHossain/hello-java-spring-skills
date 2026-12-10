package com.elioo.gateway.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.util.unit.DataSize;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;

import com.elioo.gateway.core.filters.MDCKeys;
import com.elioo.gateway.core.validation.ErrorCode;
import com.elioo.gateway.edge.GatewayAttributes;
import com.elioo.gateway.error.Refusals;
import com.elioo.gateway.route.RouteTarget;
import com.elioo.gateway.tenant.TenantDecision;
import com.elioo.gateway.tenant.TenantGate;
import com.elioo.gateway.tenant.TenantHeaders;
import com.elioo.gateway.tenant.TenantMode;
import com.elioo.gateway.tenant.TenantRecord;
import com.elioo.gateway.tenant.TenantStatus;

import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/** The gate's every answer: nothing goes on to a route that needs a token without an active verdict. */
class TokenCheckWebFilterTest {

    private static final RouteTarget TOKEN_ROUTE = target(false);
    private static final RouteTarget PUBLIC_ROUTE = target(true);

    private final TokenCheck tokenCheck = mock(TokenCheck.class);
    private final Refusals refusals = mock(Refusals.class);
    private final AtomicReference<ServerWebExchange> passed = new AtomicReference<>();
    private final AtomicReference<String> mdcUser = new AtomicReference<>();
    private final WebFilterChain chain = exchange -> Mono.deferContextual(context -> {
        passed.set(exchange);
        mdcUser.set(context.getOrDefault(MDCKeys.USER_ID, null));
        return Mono.empty();
    });

    private static RouteTarget target(boolean publicRoute) {
        return new RouteTarget("appointment", URI.create("http://appointment"), Duration.ofSeconds(10),
                DataSize.ofMegabytes(1), Optional.empty(), publicRoute, false);
    }

    @BeforeEach
    void setUp() {
        when(refusals.refuse(any(), any())).thenReturn(Mono.empty());
        when(refusals.refuse(any(), any(), any())).thenReturn(Mono.empty());
    }

    private static MockServerWebExchange exchange(RouteTarget target, String authorization) {
        MockServerHttpRequest.BaseBuilder<?> request = MockServerHttpRequest.get("/api/v2/appointment/patient/x");
        if (authorization != null) {
            request.header(HttpHeaders.AUTHORIZATION, authorization);
        }
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        if (target != null) {
            exchange.getAttributes().put(GatewayAttributes.ROUTE_TARGET, target);
        }
        return exchange;
    }

    private void run(TokenSource source, ServerWebExchange exchange) {
        StepVerifier.create(new TokenCheckWebFilter(tokenCheck, refusals, source).filter(exchange, chain))
                .verifyComplete();
    }

    private static TokenSource bearer() {
        return exchange -> Mono.just(BearerTokens.from(exchange.getRequest()));
    }

    @Test
    void activeVerdictRelaysTheSameTokenWithTheSubject() {
        when(tokenCheck.check("t1")).thenReturn(Mono.just(new TokenVerdict.Active("u1")));
        MockServerWebExchange exchange = exchange(TOKEN_ROUTE, "Bearer t1");

        run(bearer(), exchange);

        assertThat(passed.get().getRequest().getHeaders().get(HttpHeaders.AUTHORIZATION)).containsExactly("Bearer t1");
        assertThat((String) exchange.getAttribute(GatewayAttributes.USER_ID)).isEqualTo("u1");
        assertThat(mdcUser.get()).isEqualTo("u1");
    }

    @Test
    void theSourcesTokenReplacesTheClientsAuthorization() {
        when(tokenCheck.check("session-token")).thenReturn(Mono.just(new TokenVerdict.Active("u1")));

        run(exchange -> Mono.just(Optional.of("session-token")), exchange(TOKEN_ROUTE, "Bearer client-token"));

        assertThat(passed.get().getRequest().getHeaders().get(HttpHeaders.AUTHORIZATION))
                .containsExactly("Bearer session-token");
        verify(tokenCheck, never()).check("client-token");
    }

    @Test
    void publicRouteAndUnroutedRequestGoOnUncheckedWithoutAuthorization() {
        for (RouteTarget target : new RouteTarget[] {PUBLIC_ROUTE, null}) {
            passed.set(null);
            MockServerWebExchange exchange = exchange(target, "Bearer t1");

            run(bearer(), exchange);

            assertThat(passed.get().getRequest().getHeaders().containsHeader(HttpHeaders.AUTHORIZATION)).isFalse();
            assertThat((String) exchange.getAttribute(GatewayAttributes.USER_ID)).isNull();
        }
        verify(tokenCheck, never()).check(any());
    }

    @Test
    void noTokenEmptySourceOrBlankTokenIs401WithoutACheck() {
        TokenSource[] sources = {
            exchange -> Mono.just(Optional.empty()),
            exchange -> Mono.empty(),
            exchange -> Mono.just(Optional.of(" "))
        };
        for (TokenSource source : sources) {
            run(source, exchange(TOKEN_ROUTE, null));
        }

        verify(tokenCheck, never()).check(any());
        verify(refusals, times(3)).refuse(any(), eq(ErrorCode.AUTH_REQUIRED));
        assertThat(passed.get()).isNull();
    }

    @Test
    void inactiveOrActiveWithoutASubjectIs401() {
        when(tokenCheck.check("t1")).thenReturn(Mono.just(new TokenVerdict.Inactive("expired")));
        when(tokenCheck.check("t2")).thenReturn(Mono.just(new TokenVerdict.Active(" ")));

        run(bearer(), exchange(TOKEN_ROUTE, "Bearer t1"));
        run(bearer(), exchange(TOKEN_ROUTE, "Bearer t2"));

        verify(refusals, times(2)).refuse(any(), eq(ErrorCode.AUTH_REQUIRED));
        assertThat(passed.get()).isNull();
    }

    @Test
    void unavailableErrorOrNoAnswerIs503WithRetryAfter() {
        when(tokenCheck.check("t1")).thenReturn(Mono.just(new TokenVerdict.Unavailable("introspection")));
        when(tokenCheck.check("t2")).thenReturn(Mono.error(new IllegalStateException("boom")));
        when(tokenCheck.check("t3")).thenReturn(Mono.empty());

        for (String token : new String[] {"t1", "t2", "t3"}) {
            run(bearer(), exchange(TOKEN_ROUTE, "Bearer " + token));
        }

        verify(refusals, times(3))
                .refuse(any(), eq(ErrorCode.DOWNSTREAM_UNAVAILABLE), eq(Duration.ofSeconds(10)));
        verify(refusals, never()).refuse(any(), eq(ErrorCode.AUTH_REQUIRED));
        assertThat(passed.get()).isNull();
    }

    @Test
    void inactiveTellsTheSourceThen401() {
        when(tokenCheck.check("t1")).thenReturn(Mono.just(new TokenVerdict.Inactive("revoked")));
        AtomicReference<ServerWebExchange> told = new AtomicReference<>();
        TokenSource session = new TokenSource() {
            @Override
            public Mono<Optional<String>> token(ServerWebExchange exchange) {
                return Mono.just(Optional.of("t1"));
            }

            @Override
            public Mono<Void> rejected(ServerWebExchange exchange) {
                return Mono.fromRunnable(() -> told.set(exchange));
            }
        };
        MockServerWebExchange exchange = exchange(TOKEN_ROUTE, null);

        run(session, exchange);

        assertThat(told.get()).isSameAs(exchange);
        verify(refusals).refuse(any(), eq(ErrorCode.AUTH_REQUIRED));
        assertThat(passed.get()).isNull();
    }

    @Test
    void aSourceThatCannotBeEndedStillAnswers401() {
        when(tokenCheck.check("t1")).thenReturn(Mono.just(new TokenVerdict.Inactive("revoked")));
        TokenSource session = new TokenSource() {
            @Override
            public Mono<Optional<String>> token(ServerWebExchange exchange) {
                return Mono.just(Optional.of("t1"));
            }

            @Override
            public Mono<Void> rejected(ServerWebExchange exchange) {
                return Mono.error(new IllegalStateException("redis down"));
            }
        };

        run(session, exchange(TOKEN_ROUTE, null));

        verify(refusals).refuse(any(), eq(ErrorCode.AUTH_REQUIRED));
        assertThat(passed.get()).isNull();
    }

    @Test
    void aSourceThatFailsIs503WithoutACheck() {
        run(exchange -> Mono.error(new IllegalStateException("session unreadable")), exchange(TOKEN_ROUTE, "Bearer t1"));

        verify(tokenCheck, never()).check(any());
        verify(refusals).refuse(any(), eq(ErrorCode.DOWNSTREAM_UNAVAILABLE), eq(Duration.ofSeconds(10)));
        assertThat(passed.get()).isNull();
    }

    @Test
    void aFailureAfterTheCheckIsNotTakenForTheSources() {
        when(tokenCheck.check("t1")).thenReturn(Mono.just(new TokenVerdict.Active("u1")));
        WebFilterChain failing = exchange -> Mono.error(new IllegalStateException("downstream"));

        StepVerifier.create(new TokenCheckWebFilter(tokenCheck, refusals, bearer())
                        .filter(exchange(TOKEN_ROUTE, "Bearer t1"), failing))
                .verifyErrorMessage("downstream");

        verify(refusals, never()).refuse(any(), any(), any());
    }

    // ---- the tenant gate ----

    private static final TenantRecord ACME = new TenantRecord("acme", Set.of(TenantMode.REALM),
            new TenantRecord.Identity("t-acme", null, List.of()), List.of(), TenantStatus.ACTIVE,
            OptionalInt.empty(), Instant.parse("2026-12-08T10:00:00Z"));

    private void runGated(TenantGate gate, TokenSource source, ServerWebExchange exchange) {
        StepVerifier.create(new TokenCheckWebFilter(tokenCheck, refusals, source, gate).filter(exchange, chain))
                .verifyComplete();
    }

    private final AtomicReference<String> mdcTenant = new AtomicReference<>();
    private final WebFilterChain tenantChain = exchange -> Mono.deferContextual(context -> {
        passed.set(exchange);
        mdcUser.set(context.getOrDefault(MDCKeys.USER_ID, null));
        mdcTenant.set(context.getOrDefault(MDCKeys.TENANT_ID, null));
        return Mono.empty();
    });

    @Test
    void gateRefusalIs403WithoutEndingSession() {
        when(tokenCheck.check("t1")).thenReturn(Mono.just(new TokenVerdict.Active("u1")));
        AtomicReference<ServerWebExchange> told = new AtomicReference<>();
        TokenSource session = new TokenSource() {
            @Override
            public Mono<Optional<String>> token(ServerWebExchange exchange) {
                return Mono.just(Optional.of("t1"));
            }

            @Override
            public Mono<Void> rejected(ServerWebExchange exchange) {
                return Mono.fromRunnable(() -> told.set(exchange));
            }
        };
        TenantGate gate = (exchange, active) ->
                Mono.just(new TenantDecision.Refuse(ErrorCode.TENANT_SUSPENDED, null, "suspended"));

        runGated(gate, session, exchange(TOKEN_ROUTE, null));

        verify(refusals).refuse(any(), eq(ErrorCode.TENANT_SUSPENDED));
        verify(refusals, never()).refuse(any(), eq(ErrorCode.AUTH_REQUIRED));
        assertThat(told.get()).as("TokenSource.rejected is never called for a gate refusal").isNull();
        assertThat(passed.get()).isNull();
    }

    @Test
    void notReadyHasRetryAfter5() {
        when(tokenCheck.check("t1")).thenReturn(Mono.just(new TokenVerdict.Active("u1")));
        TenantGate gate = (exchange, active) -> Mono.just(
                new TenantDecision.Refuse(ErrorCode.TENANT_NOT_READY, Duration.ofSeconds(5), "not-ready"));

        runGated(gate, bearer(), exchange(TOKEN_ROUTE, "Bearer t1"));

        verify(refusals).refuse(any(), eq(ErrorCode.TENANT_NOT_READY), eq(Duration.ofSeconds(5)));
        assertThat(passed.get()).isNull();
    }

    @Test
    void admitSetsTenantAndUserRef() {
        when(tokenCheck.check("t1")).thenReturn(Mono.just(new TokenVerdict.Active("svc")));
        TenantGate gate = (exchange, active) -> Mono.just(new TenantGate.Admit(ACME, Optional.of("dr-001")));
        MockServerWebExchange exchange = exchange(TOKEN_ROUTE, "Bearer t1");

        StepVerifier.create(new TokenCheckWebFilter(tokenCheck, refusals, bearer(), gate).filter(exchange, tenantChain))
                .verifyComplete();

        assertThat((String) exchange.getAttribute(GatewayAttributes.USER_ID)).isEqualTo("ref:dr-001");
        assertThat((TenantRecord) exchange.getAttribute(GatewayAttributes.TENANT)).isSameAs(ACME);
        HttpHeaders headers = passed.get().getRequest().getHeaders();
        assertThat(headers.get(HttpHeaders.AUTHORIZATION)).containsExactly("Bearer t1");
        assertThat(headers.get(TenantHeaders.SUBJECT_REF)).containsExactly("dr-001");
        assertThat(mdcUser.get()).isEqualTo("ref:dr-001");
        assertThat(mdcTenant.get()).isEqualTo("acme");
    }

    @Test
    void admitWithoutTenantLeavesNoTenantTrace() {
        when(tokenCheck.check("t1")).thenReturn(Mono.just(new TokenVerdict.Active("u1")));
        MockServerWebExchange exchange = exchange(TOKEN_ROUTE, "Bearer t1");

        StepVerifier.create(new TokenCheckWebFilter(tokenCheck, refusals, bearer(), TenantGate.OFF)
                .filter(exchange, tenantChain)).verifyComplete();

        assertThat((TenantRecord) exchange.getAttribute(GatewayAttributes.TENANT)).isNull();
        assertThat(mdcTenant.get()).isNull();
        assertThat(passed.get().getRequest().getHeaders().containsHeader(TenantHeaders.SUBJECT_REF)).isFalse();
        assertThat(mdcUser.get()).isEqualTo("u1");
    }

    @Test
    void gateErrorIs503() {
        when(tokenCheck.check("t1")).thenReturn(Mono.just(new TokenVerdict.Active("u1")));
        TenantGate gate = (exchange, active) -> Mono.error(new IllegalStateException("boom"));
        AtomicReference<ServerWebExchange> told = new AtomicReference<>();
        TokenSource session = new TokenSource() {
            @Override
            public Mono<Optional<String>> token(ServerWebExchange exchange) {
                return Mono.just(Optional.of("t1"));
            }

            @Override
            public Mono<Void> rejected(ServerWebExchange exchange) {
                return Mono.fromRunnable(() -> told.set(exchange));
            }
        };

        runGated(gate, session, exchange(TOKEN_ROUTE, null));

        verify(refusals).refuse(any(), eq(ErrorCode.DOWNSTREAM_UNAVAILABLE), eq(Duration.ofSeconds(10)));
        assertThat(told.get()).isNull();
        assertThat(passed.get()).isNull();
    }
}
