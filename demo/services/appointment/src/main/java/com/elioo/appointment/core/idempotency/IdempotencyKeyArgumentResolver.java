package com.elioo.appointment.core.idempotency;

import java.util.Map;
import java.util.function.Supplier;

import org.springframework.context.ApplicationContext;
import org.springframework.core.MethodParameter;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.reactive.BindingContext;
import org.springframework.web.reactive.HandlerMapping;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.result.method.HandlerMethodArgumentResolver;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.util.pattern.PathPattern;

import com.elioo.appointment.core.security.Caller;
import com.elioo.appointment.core.security.CallerArgumentResolver;
import com.elioo.appointment.core.security.CallerContextFilter;
import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

import reactor.core.publisher.Mono;

/**
 * Gives a controller method its {@link IdempotencyKey} (P44): declare the parameter, then call
 * {@code key.withCommand(command)} once the body is read. A functional handler calls
 * {@link #from(ServerRequest)} instead.
 *
 * <ul>
 *   <li>The key: the {@value IdempotencyKey#HEADER} header, checked by
 *       {@link IdempotencyKey#checkHeader}.</li>
 *   <li>The scope: the caller's {@code userId}, prefixed with its tenant when it has one
 *       ({@link IdempotencyKey#scopeOf}): the {@link Caller} {@link CallerContextFilter} recorded in
 *       the Reactor context, else the one of the {@link ReactiveSecurityContextHolder}'s
 *       authentication. No caller, or Spring's anonymous one, is {@code AUTH_REQUIRED}: a public
 *       route has no caller, so there a key answers 401.</li>
 *   <li>The fingerprint's request line: the method, the route pattern the handler mapping (or the
 *       router) matched, and the path variables it resolved.</li>
 * </ul>
 */
public class IdempotencyKeyArgumentResolver implements HandlerMethodArgumentResolver {

    private final RequestFingerprint fingerprints;

    public IdempotencyKeyArgumentResolver(RequestFingerprint fingerprints) {
        this.fingerprints = fingerprints;
    }

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return IdempotencyKey.class.equals(parameter.getParameterType());
    }

    @Override
    public Mono<Object> resolveArgument(MethodParameter parameter, BindingContext bindingContext,
                                        ServerWebExchange exchange) {
        PathPattern pattern = exchange.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        Map<String, String> pathVariables = exchange.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        return resolve(exchange.getRequest().getHeaders().getFirst(IdempotencyKey.HEADER),
                exchange.getRequest().getMethod().name(), pattern, pathVariables, () -> fingerprints)
                .cast(Object.class);
    }

    /**
     * The key of a functional request: the pattern from {@link RouterFunctions#MATCHING_PATTERN_ATTRIBUTE},
     * the variables from {@link ServerRequest#pathVariables()}, and the {@link RequestFingerprint}
     * bean from the request's application context, the one controllers get.
     */
    public static Mono<IdempotencyKey> from(ServerRequest request) {
        PathPattern pattern = (PathPattern) request.attribute(RouterFunctions.MATCHING_PATTERN_ATTRIBUTE).orElse(null);
        return resolve(request.headers().firstHeader(IdempotencyKey.HEADER), request.method().name(), pattern,
                request.pathVariables(), () -> fingerprintsOf(request));
    }

    private static Mono<IdempotencyKey> resolve(String header, String method, PathPattern pattern,
                                                Map<String, String> pathVariables,
                                                Supplier<RequestFingerprint> fingerprints) {
        return Mono.fromCallable(() -> IdempotencyKey.checkHeader(header))
                .flatMap(key -> caller().map(caller -> IdempotencyKey.of(IdempotencyKey.scopeOf(caller), key, method,
                        pattern == null ? null : pattern.getPatternString(),
                        pathVariables == null ? Map.of() : pathVariables, fingerprints.get())));
    }

    /**
     * The request's caller, as {@link CallerContextFilter} recorded it ({@code X-Subject-Ref} applied, a service token's
     * tenant dropped); without that filter, the authentication's. No caller, or Spring's anonymous one, is
     * {@code AUTH_REQUIRED}.
     */
    private static Mono<Caller> caller() {
        Mono<Caller> authenticated = ReactiveSecurityContextHolder.getContext()
                .mapNotNull(SecurityContext::getAuthentication)
                .filter(authentication -> authentication.isAuthenticated()
                        && !(authentication instanceof AnonymousAuthenticationToken))
                .map(CallerArgumentResolver::callerOf);
        return Mono.deferContextual(context -> context.<Caller>getOrEmpty(CallerContextFilter.CALLER_ATTRIBUTE)
                        .map(Mono::just)
                        .orElse(authenticated))
                .switchIfEmpty(Mono.error(() -> new AppException(ErrorCode.AUTH_REQUIRED)));
    }

    private static RequestFingerprint fingerprintsOf(ServerRequest request) {
        ApplicationContext context = request.exchange().getApplicationContext();
        if (context == null) {
            throw new IllegalStateException("IdempotencyKeyArgumentResolver.from needs the request's application context");
        }
        return context.getBean(RequestFingerprint.class);
    }
}
