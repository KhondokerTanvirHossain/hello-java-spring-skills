package com.elioo.gateway.edge;

import java.util.List;

import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.http.HttpMethod;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.reactive.CorsProcessor;
import org.springframework.web.cors.reactive.CorsUtils;
import org.springframework.web.cors.reactive.DefaultCorsProcessor;
import org.springframework.web.cors.reactive.UrlBasedCorsConfigurationSource;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import com.elioo.gateway.core.validation.ErrorCode;
import com.elioo.gateway.error.Refusals;

import reactor.core.publisher.Mono;

/**
 * CORS for browsers on another origin: only when {@code elioo.gateway.cors.allowed-origins} is set,
 * only for {@code /api/**} on the app host, and never with credentials. A rejected request is a 403
 * {@code AUTH_FORBIDDEN} in the envelope.
 */
@Configuration
public class CorsConfig {

    private static final String ALLOWED_ORIGINS = "elioo.gateway.cors.allowed-origins";

    @Bean
    @Conditional(OriginsSet.class)
    WebFilter corsFilter(EdgeProperties properties, Refusals refusals) {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(properties.cors().allowedOrigins());
        config.setAllowedMethods(List.of(HttpMethod.GET.name(), HttpMethod.POST.name(), HttpMethod.PUT.name(),
                HttpMethod.PATCH.name(), HttpMethod.DELETE.name()));
        config.setAllowedHeaders(List.of("Authorization", "Content-Type", "Idempotency-Key", "trace-id"));
        config.setExposedHeaders(List.of("Trace-Id", "Retry-After"));
        config.setAllowCredentials(false);
        config.setMaxAge(600L);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", config);
        return new RefusingCorsFilter(source, refusals);
    }

    /**
     * Applies the allowlist, and writes the envelope itself on a rejection: the processor can only
     * set a status, it cannot write a body reactively.
     */
    static final class RefusingCorsFilter implements WebFilter, Ordered {

        private final UrlBasedCorsConfigurationSource source;
        private final Refusals refusals;
        private final CorsProcessor processor = new DefaultCorsProcessor();

        RefusingCorsFilter(UrlBasedCorsConfigurationSource source, Refusals refusals) {
            this.source = source;
            this.refusals = refusals;
        }

        @Override
        public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
            if (Boolean.TRUE.equals(exchange.getAttribute(GatewayAttributes.AUTH_HOST))
                    || !CorsUtils.isCorsRequest(exchange.getRequest())) {
                return chain.filter(exchange);
            }
            CorsConfiguration config = source.getCorsConfiguration(exchange);
            if (config == null) {
                return chain.filter(exchange);
            }
            if (!processor.process(config, exchange)) {
                exchange.getResponse().setStatusCode(null);
                return refusals.refuse(exchange, ErrorCode.AUTH_FORBIDDEN);
            }
            return CorsUtils.isPreFlightRequest(exchange.getRequest()) ? Mono.empty() : chain.filter(exchange);
        }

        @Override
        public int getOrder() {
            return Ordered.HIGHEST_PRECEDENCE + 40;
        }
    }

    /** True when at least one origin is configured, as a list or as one comma-separated value. */
    static final class OriginsSet implements Condition {

        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return Binder.get(context.getEnvironment())
                    .bind(ALLOWED_ORIGINS, Bindable.listOf(String.class))
                    .map(origins -> origins.stream().anyMatch(o -> !o.isBlank()))
                    .orElse(false);
        }
    }
}
