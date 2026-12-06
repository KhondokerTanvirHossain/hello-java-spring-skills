package com.elioo.gateway.edge;

import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.elioo.gateway.core.filters.HeaderNames;
import com.elioo.gateway.core.filters.TraceIds;
import com.elioo.gateway.core.validation.ErrorCode;
import com.elioo.gateway.error.Refusals;
import com.elioo.gateway.trace.CurrentTrace;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

/**
 * What a client sends and the services must never believe, removed on both hosts (P49): the identity
 * headers, the trace context and baggage headers, a plain {@code userId}, and the client's own
 * {@code client-request-id}. A safe {@code trace-id} is kept as an attribute, to travel as
 * {@code client-request-id}; the header itself never travels. {@code Idempotency-Key} is checked here.
 *
 * <p>Also writes the {@code Trace-Id} response header before anything can refuse the request, since a
 * refusal reads its {@code meta.requestId} from that header.
 */
@Component
@RequiredArgsConstructor
public class HeaderHygieneFilter implements WebFilter, Ordered {

    static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    private static final Pattern IDEMPOTENCY_KEY_VALUE = Pattern.compile("[A-Za-z0-9_-]{1,255}");
    private static final List<String> REMOVED = List.of(
            HeaderNames.IDENTITY, "x-roles", HeaderNames.TRACEPARENT, "tracestate", HeaderNames.BAGGAGE,
            HeaderNames.CLIENT_REQUEST_ID, "userId");

    private final ClientIpResolver clientIp;
    private final Refusals refusals;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        exchange.getResponse().getHeaders().set(HeaderNames.TRACE_ID,
                TraceIds.w3cOrNew(CurrentTrace.traceId(exchange)));

        List<String> keys = exchange.getRequest().getHeaders().getValuesAsList(IDEMPOTENCY_KEY);
        boolean keyPresent = exchange.getRequest().getHeaders().containsHeader(IDEMPOTENCY_KEY);
        if (keyPresent && (keys.size() != 1 || !IDEMPOTENCY_KEY_VALUE.matcher(keys.get(0)).matches())) {
            return refusals.refuse(exchange, ErrorCode.FIELD_INVALID);
        }

        Optional<String> clientRequestId =
                TraceIds.clientRequestId(exchange.getRequest().getHeaders().getFirst(HeaderNames.TRACE_ID));
        exchange.getAttributes().put(GatewayAttributes.CLIENT_IP, clientIp.resolve(exchange.getRequest()));
        clientRequestId.ifPresent(id -> exchange.getAttributes().put(GatewayAttributes.CLIENT_REQUEST_ID, id));

        ServerWebExchange clean = exchange.mutate()
                .request(request -> request.headers(headers -> {
                    REMOVED.forEach(headers::remove);
                    headers.remove(HeaderNames.TRACE_ID);
                }))
                .build();
        return chain.filter(clean);
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 10;
    }
}
