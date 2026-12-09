package com.elioo.gateway.core.filters;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.WebFilterChain;

import com.elioo.gateway.core.logging.ContextPropagationConfig;
import com.elioo.gateway.edge.GatewayAttributes;
import com.elioo.gateway.tenant.TenantMode;
import com.elioo.gateway.tenant.TenantRecord;
import com.elioo.gateway.tenant.TenantStatus;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Hooks;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;
import reactor.util.context.Context;

/**
 * {@code tenantId} in a log line is the request's resolved tenant or nothing, and nothing of it is left on a
 * thread afterwards: not after completion, not after an error, not after a cancel (P51, F2).
 */
class IWebFilterTenantMdcTest {

    private static final TenantRecord ACME = new TenantRecord("acme", Set.of(TenantMode.REALM),
            new TenantRecord.Identity("t-acme", null, List.of()), List.of(), TenantStatus.ACTIVE,
            OptionalInt.empty(), Instant.parse("2026-12-08T10:00:00Z"));

    private final IWebFilter filter = new IWebFilter();
    /** Takes each event's MDC when it is logged, not when the test reads it (logback reads it lazily otherwise). */
    private final ListAppender<ILoggingEvent> lines = new ListAppender<>() {
        @Override
        protected void append(ILoggingEvent event) {
            event.prepareForDeferredProcessing();
            super.append(event);
        }
    };
    private final Logger logger = (Logger) LoggerFactory.getLogger(IWebFilter.class);

    @BeforeEach
    void capture() {
        lines.start();
        logger.addAppender(lines);
        MDC.clear();
    }

    @AfterEach
    void release() {
        logger.detachAppender(lines);
        MDC.clear();
        Hooks.disableAutomaticContextPropagation();
    }

    private static MockServerWebExchange exchange(TenantRecord tenant) {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/x"));
        exchange.getAttributes().put(GatewayAttributes.USER_ID, "u1");
        if (tenant != null) {
            exchange.getAttributes().put(GatewayAttributes.TENANT, tenant);
        }
        return exchange;
    }

    private Map<String, String> loggedMdc(int index) {
        return lines.list.get(index).getMDCPropertyMap();
    }

    @Test
    void tenantlessLineOnAThreadHoldingAStaleTenantHasNoTenantId() {
        MockServerWebExchange first = exchange(ACME);
        filter.filter(first, e -> e.getResponse().setComplete()).block();
        MDC.put(MDCKeys.TENANT_ID, "acme");

        filter.filter(exchange(null), e -> e.getResponse().setComplete()).block();

        assertThat(lines.list).hasSize(2);
        assertThat(loggedMdc(0)).containsEntry(MDCKeys.TENANT_ID, "acme");
        assertThat(loggedMdc(1)).doesNotContainKey(MDCKeys.TENANT_ID);
        assertThat(lines.list.get(1).getFormattedMessage()).doesNotContain("tenantId");
        assertThat(MDC.get(MDCKeys.TENANT_ID)).as("what the thread held is put back").isEqualTo("acme");
    }

    /** The request's context as the token filter writes it; the one place the tests bind the tenant. */
    private static <T> Mono<T> asTheTokenFilterBinds(Mono<T> downstream) {
        return downstream.contextWrite(Context.of(MDCKeys.USER_ID, "u1", MDCKeys.TENANT_ID, "acme"));
    }

    private static void withPropagation() {
        Hooks.enableAutomaticContextPropagation();
        new ContextPropagationConfig();
    }

    /** True when no thread this test used holds a tenant or user: this one and eight of the scheduler's. */
    private static void assertNoThreadHoldsTenantOrUser() {
        // a worker may still be closing the access line's scope for a moment
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(MDC.get(MDCKeys.TENANT_ID)).as("this thread tenant").isNull();
            assertThat(MDC.get(MDCKeys.USER_ID)).as("this thread user").isNull();
            List<String> held = Flux.range(0, 8)
                    .flatMap(i -> Mono.fromCallable(() -> MDC.get(MDCKeys.TENANT_ID) + "/" + MDC.get(MDCKeys.USER_ID))
                            .subscribeOn(Schedulers.boundedElastic()))
                    .collectList().block();
            assertThat(held).as("scheduler threads").containsOnly("null/null");
        });
    }

    @Test
    void errorOnAnotherThreadLeavesNoTenantOrUserOnAnyThread() {
        withPropagation();
        MockServerWebExchange exchange = exchange(ACME);
        AtomicReference<String> seenOnWorker = new AtomicReference<>();
        WebFilterChain chain = e -> asTheTokenFilterBinds(Mono.just(1).publishOn(Schedulers.boundedElastic())
                .doOnNext(x -> seenOnWorker.set(MDC.get(MDCKeys.TENANT_ID) + "/" + MDC.get(MDCKeys.USER_ID)))
                .<Void>flatMap(x -> Mono.error(new IllegalStateException("downstream"))));

        filter.filter(exchange, chain).onErrorResume(error -> Mono.empty()).block();
        filter.finish(exchange.getResponse());

        assertThat(seenOnWorker.get()).as("the context was bound on the worker").isEqualTo("acme/u1");
        assertThat(lines.list).hasSize(1);
        assertThat(loggedMdc(0)).containsEntry(MDCKeys.TENANT_ID, "acme").containsEntry(MDCKeys.USER_ID, "u1");
        assertNoThreadHoldsTenantOrUser();
    }

    @Test
    void errorAfterCommitLeavesNoTenantOrUserOnAnyThread() {
        withPropagation();
        MockServerWebExchange exchange = exchange(ACME);
        AtomicReference<String> seenOnWorker = new AtomicReference<>();
        WebFilterChain chain = e -> asTheTokenFilterBinds(Mono.just(1).publishOn(Schedulers.boundedElastic())
                .doOnNext(x -> seenOnWorker.set(MDC.get(MDCKeys.TENANT_ID)))
                .then(Mono.defer(() -> {
                    e.getResponse().setStatusCode(HttpStatus.OK);
                    return e.getResponse().setComplete();
                }))
                .then(Mono.<Void>error(new IllegalStateException("body broke"))));

        filter.filter(exchange, chain).onErrorResume(error -> Mono.empty()).block();

        assertThat(seenOnWorker.get()).isEqualTo("acme");
        // doFinally runs after the error reached the subscriber, on the worker
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(lines.list).hasSize(1));
        assertThat(loggedMdc(0)).containsEntry(MDCKeys.TENANT_ID, "acme");
        assertNoThreadHoldsTenantOrUser();
    }

    /** A cancelled request still has its one line; its cancel handlers ran inside the bound context. */
    @Test
    void cancelLeavesNoTenantOrUserOnAnyThread() {
        withPropagation();
        MockServerWebExchange exchange = exchange(ACME);
        AtomicReference<String> seenOnWorker = new AtomicReference<>();
        AtomicReference<String> seenInCancel = new AtomicReference<>();
        WebFilterChain chain = e -> asTheTokenFilterBinds(Mono.just(1).publishOn(Schedulers.boundedElastic())
                .doOnNext(x -> seenOnWorker.set(MDC.get(MDCKeys.TENANT_ID) + "/" + MDC.get(MDCKeys.USER_ID)))
                .then(Mono.<Void>never())
                .doOnCancel(() -> seenInCancel.set(MDC.get(MDCKeys.TENANT_ID) + "/" + MDC.get(MDCKeys.USER_ID))));

        StepVerifier.create(filter.filter(exchange, chain))
                .then(() -> await().atMost(Duration.ofSeconds(5)).until(() -> seenOnWorker.get() != null))
                .thenCancel().verify();

        assertThat(seenOnWorker.get()).as("bound on the worker").isEqualTo("acme/u1");
        assertThat(seenInCancel.get()).as("bound while the cancel ran").isEqualTo("acme/u1");
        assertThat(lines.list).hasSize(1);
        assertThat(loggedMdc(0)).containsEntry(MDCKeys.TENANT_ID, "acme");
        assertNoThreadHoldsTenantOrUser();
    }
}
