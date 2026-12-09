package com.elioo.gateway.core.filters;

import static org.assertj.core.api.Assertions.assertThat;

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
    private final ListAppender<ILoggingEvent> lines = new ListAppender<>();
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

    @Test
    void errorLeavesNoTenantOrUserOnTheThread() {
        MockServerWebExchange exchange = exchange(ACME);
        WebFilterChain chain = e -> {
            e.getResponse().setStatusCode(HttpStatus.OK);
            return e.getResponse().setComplete().then(Mono.error(new IllegalStateException("downstream")));
        };

        filter.filter(exchange, chain).onErrorResume(error -> Mono.empty()).block();

        assertThat(lines.list).hasSize(1);
        assertThat(loggedMdc(0)).containsEntry(MDCKeys.TENANT_ID, "acme").containsEntry(MDCKeys.USER_ID, "u1");
        assertThat(MDC.get(MDCKeys.TENANT_ID)).isNull();
        assertThat(MDC.get(MDCKeys.USER_ID)).isNull();
    }

    @Test
    void errorBeforeCommitWrittenByTheLastResortLeavesNothingToo() {
        MockServerWebExchange exchange = exchange(ACME);

        filter.filter(exchange, e -> Mono.error(new IllegalStateException("gone"))).onErrorResume(error -> Mono.empty())
                .block();
        filter.finish(exchange.getResponse());

        assertThat(lines.list).hasSize(1);
        assertThat(loggedMdc(0)).containsEntry(MDCKeys.TENANT_ID, "acme");
        assertThat(MDC.get(MDCKeys.TENANT_ID)).isNull();
        assertThat(MDC.get(MDCKeys.USER_ID)).isNull();
    }

    /**
     * The request's context carries the tenant the way the token filter writes it; a cancel runs the
     * downstream's cancel handlers and the filter's own line on the cancelling thread. Afterwards no thread
     * (this one, nor a scheduler's) holds a tenant.
     */
    @Test
    void cancelLeavesNoTenantOnAnyThread() throws Exception {
        Hooks.enableAutomaticContextPropagation();
        new ContextPropagationConfig();
        MockServerWebExchange exchange = exchange(ACME);
        AtomicReference<String> seenInCancel = new AtomicReference<>();
        WebFilterChain chain = e -> Mono.never()
                .doOnCancel(() -> seenInCancel.set(MDC.get(MDCKeys.TENANT_ID)))
                .publishOn(Schedulers.boundedElastic()).then()
                .contextWrite(Context.of(MDCKeys.USER_ID, "u1", MDCKeys.TENANT_ID, "acme"));

        StepVerifier.create(filter.filter(exchange, chain)).thenAwait().thenCancel().verify();

        assertThat(lines.list).as("a cancelled request still has its one line").hasSize(1);
        assertThat(loggedMdc(0)).containsEntry(MDCKeys.TENANT_ID, "acme");
        assertThat(MDC.get(MDCKeys.TENANT_ID)).as("this thread").isNull();
        assertThat(MDC.get(MDCKeys.USER_ID)).isNull();
        String onWorker = Mono.fromCallable(() -> String.valueOf(MDC.get(MDCKeys.TENANT_ID)))
                .subscribeOn(Schedulers.boundedElastic()).block();
        assertThat(onWorker).as("a scheduler's thread").isEqualTo("null");
    }
}
