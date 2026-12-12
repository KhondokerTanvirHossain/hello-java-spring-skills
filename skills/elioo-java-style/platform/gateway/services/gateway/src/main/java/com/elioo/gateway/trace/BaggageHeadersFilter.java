package com.elioo.gateway.trace;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import com.elioo.gateway.core.filters.HeaderNames;
import com.elioo.gateway.edge.GatewayAttributes;

/**
 * After an active verdict the gateway puts {@code baggage: userId=<sub>} on the request to the
 * service, and nothing else does (P42). It replaces whatever the header held, and writes nothing when
 * no caller is known. It runs last, after Spring Cloud Gateway's observed-request filter (ordered just
 * ahead of it in {@link TraceConfig}), which removes every propagation field, {@code baggage} included,
 * before it injects the trace context. The value is percent-encoded (RFC 3986): a space is {@code %20}, never the
 * form encoding's {@code +}, which the services' W3C baggage decoder keeps as a literal {@code +}.
 */
@Component
public class BaggageHeadersFilter implements HttpHeadersFilter, Ordered {

    static final int ORDER = Ordered.LOWEST_PRECEDENCE;

    @Override
    public HttpHeaders filter(HttpHeaders input, ServerWebExchange exchange) {
        HttpHeaders out = new HttpHeaders();
        input.forEach((name, values) -> {
            if (!name.equalsIgnoreCase(HeaderNames.BAGGAGE)) {
                out.put(name, new ArrayList<>(values));
            }
        });
        String userId = exchange.getAttribute(GatewayAttributes.USER_ID);
        if (userId != null && !userId.isBlank()) {
            out.set(HeaderNames.BAGGAGE, "userId=" + percentEncoded(userId));
        }
        return out;
    }

    /** Form encoding with its one difference from percent-encoding undone: a literal {@code +} is already {@code %2B}. */
    static String percentEncoded(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    @Override
    public boolean supports(Type type) {
        return type == Type.REQUEST;
    }

    @Override
    public int getOrder() {
        return ORDER;
    }
}
