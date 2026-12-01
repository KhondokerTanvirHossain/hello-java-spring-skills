package {{root}}.core.security;

import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.core.MethodParameter;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.web.reactive.BindingContext;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.result.method.HandlerMethodArgumentResolver;
import org.springframework.web.server.ServerWebExchange;

import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;

import reactor.core.publisher.Mono;

/**
 * Turns the authenticated principal into a {@link Caller} (GUIDE §6): a controller method declares
 * a {@code Caller} parameter; a functional handler calls {@link #from(ServerRequest)}. Roles drop
 * Spring's {@code ROLE_} prefix.
 */
public class CallerArgumentResolver implements HandlerMethodArgumentResolver {

    private static final String ROLE_PREFIX = "ROLE_";

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return Caller.class.equals(parameter.getParameterType());
    }

    @Override
    public Mono<Object> resolveArgument(MethodParameter parameter, BindingContext bindingContext,
                                        ServerWebExchange exchange) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(Authentication::isAuthenticated)
                .map(CallerArgumentResolver::toCaller)
                .switchIfEmpty(Mono.error(() -> new AppException(ErrorCode.AUTH_REQUIRED)))
                .cast(Object.class);
    }

    /**
     * The caller of the current request, from the Reactor context; empty when there is none (no
     * token, or an anonymous authentication). For kit code that runs before the handler, such as
     * the route gate; a handler uses its parameter or {@link #from(ServerRequest)} instead.
     */
    public static Mono<Caller> current() {
        return ReactiveSecurityContextHolder.getContext()
                .mapNotNull(SecurityContext::getAuthentication)
                .filter(authentication -> authentication.isAuthenticated()
                        && !(authentication instanceof AnonymousAuthenticationToken))
                .map(CallerArgumentResolver::toCaller);
    }

    /** The caller of a functional request. */
    public static Mono<Caller> from(ServerRequest request) {
        return request.principal()
                .cast(Authentication.class)
                .map(CallerArgumentResolver::toCaller)
                .switchIfEmpty(Mono.error(() -> new AppException(ErrorCode.AUTH_REQUIRED)));
    }

    static Caller toCaller(Authentication authentication) {
        Set<String> roles = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .filter(authority -> authority != null && authority.startsWith(ROLE_PREFIX))
                .map(authority -> authority.substring(ROLE_PREFIX.length()))
                .collect(Collectors.toUnmodifiableSet());
        return new Caller(authentication.getName(), roles);
    }
}
