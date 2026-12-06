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
 * no caller is known. Ordered after Spring Cloud Gateway's observed-request filter, which has no
 * order of its own (so it runs last), so that nothing it injects can add to this header.
 */
@Component
public class BaggageHeadersFilter implements HttpHeadersFilter, Ordered {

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
            out.set(HeaderNames.BAGGAGE, "userId=" + URLEncoder.encode(userId, StandardCharsets.UTF_8));
        }
        return out;
    }

    @Override
    public boolean supports(Type type) {
        return type == Type.REQUEST;
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
