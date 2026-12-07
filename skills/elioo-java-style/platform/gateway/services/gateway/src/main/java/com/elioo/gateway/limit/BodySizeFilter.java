package com.elioo.gateway.limit;

import java.util.concurrent.atomic.AtomicLong;

import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.elioo.gateway.core.validation.ErrorCode;
import com.elioo.gateway.edge.GatewayAttributes;
import com.elioo.gateway.error.BodyTooLargeException;
import com.elioo.gateway.error.Refusals;
import com.elioo.gateway.route.GatewayProperties;
import com.elioo.gateway.route.RouteTarget;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The request body limit (P49), ahead of every token check. The limit is the route's own, or
 * {@code max-body-size} when no route owns the request. A {@code Content-Length} over it is refused at
 * once, 413 {@code PAYLOAD_TOO_LARGE}; any other body (chunked, or a lying length) is counted as it
 * streams, and the byte that crosses the limit signals {@link BodyTooLargeException}, which the error
 * handler answers 413 while nothing has been written back.
 */
@Component
@RequiredArgsConstructor
public class BodySizeFilter implements WebFilter, Ordered {

    private final GatewayProperties gateway;
    private final Refusals refusals;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        RouteTarget target = exchange.getAttribute(GatewayAttributes.ROUTE_TARGET);
        long limit = (target != null ? target.bodyLimit() : gateway.maxBodySize()).toBytes();
        ServerHttpRequest request = exchange.getRequest();
        if (request.getHeaders().getContentLength() > limit) {
            return refusals.refuse(exchange, ErrorCode.PAYLOAD_TOO_LARGE);
        }
        return chain.filter(exchange.mutate().request(new Counting(request, limit)).build());
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 20;
    }

    /** Counts the bytes of each subscription to the body; the buffer that crosses the limit is released, not passed. */
    private static final class Counting extends ServerHttpRequestDecorator {

        private final long limit;

        Counting(ServerHttpRequest delegate, long limit) {
            super(delegate);
            this.limit = limit;
        }

        @Override
        public Flux<DataBuffer> getBody() {
            return Flux.defer(() -> {
                AtomicLong seen = new AtomicLong();
                return super.getBody().<DataBuffer>handle((buffer, sink) -> {
                    if (seen.addAndGet(buffer.readableByteCount()) > limit) {
                        DataBufferUtils.release(buffer);
                        sink.error(new BodyTooLargeException(limit));
                    } else {
                        sink.next(buffer);
                    }
                });
            });
        }
    }
}
