package com.elioo.gateway.auth;

import java.util.Optional;
import java.util.function.Predicate;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.web.server.SecurityWebFiltersOrder;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.context.NoOpServerSecurityContextRepository;
import org.springframework.security.web.server.csrf.CookieServerCsrfTokenRepository;
import org.springframework.security.web.server.csrf.CsrfWebFilter;
import org.springframework.security.web.server.csrf.ServerCsrfTokenRequestAttributeHandler;
import org.springframework.security.web.server.savedrequest.NoOpServerRequestCache;
import org.springframework.security.web.server.util.matcher.AndServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher.MatchResult;
import org.springframework.web.server.ServerWebExchange;

import com.elioo.gateway.auth.keycloak.KeycloakEndpoints;
import com.elioo.gateway.core.validation.ErrorCode;
import com.elioo.gateway.edge.Hosts;
import com.elioo.gateway.error.Refusals;

import reactor.core.publisher.Mono;

/**
 * Spring Security's chains (P49), the first that matches serves the request:
 * <ol>
 *   <li>the auth host (Keycloak systems): no session, no CSRF, no token check; the allowlist has already
 *       chosen what reaches Keycloak, whose own headers and cookies pass untouched;</li>
 *   <li>{@code Authorization: Bearer} and no {@code SESSION} cookie (mobile, and every Firebase
 *       client): no session, no CSRF, the bearer is checked;</li>
 *   <li>everything else. On Keycloak systems the session chain: the session's token is checked, and
 *       CSRF applies to an unsafe method on a request that has a {@code SESSION} cookie (an anonymous
 *       request has no session to ride, bearer or not). On Firebase systems there are no sessions: the
 *       twin of chain 2.</li>
 * </ol>
 * In every chain Spring Security writes no headers (SecurityHeadersFilter owns them), there is no form
 * login, HTTP basic, logout page or saved request, and a refusal is the envelope: 401
 * {@code AUTH_REQUIRED} or 403 {@code AUTH_FORBIDDEN}, never a redirect. The decision itself is
 * {@link TokenCheckWebFilter}'s, so authorization lets every exchange through to it.
 */
@Configuration
public class SecurityChains {

    /** Spring Session's cookie. */
    public static final String SESSION_COOKIE = "SESSION";

    private static final String KEYCLOAK = "keycloak";
    private static final String PROVIDER = "elioo.gateway.auth.provider";

    /** The session's token. No sign-in is wired yet, so no session holds one. */
    private static final TokenSource SESSION_TOKENS = exchange -> Mono.just(Optional.empty());

    private static final TokenSource BEARER_TOKENS = exchange -> Mono.just(BearerTokens.from(exchange.getRequest()));

    @Bean
    @Order(1)
    @ConditionalOnProperty(name = PROVIDER, havingValue = KEYCLOAK, matchIfMissing = true)
    public SecurityWebFilterChain authHostChain(ServerHttpSecurity http, KeycloakEndpoints keycloak,
            Refusals refusals) {
        Optional<KeycloakEndpoints> endpoints = Optional.of(keycloak);
        return common(http, refusals)
                .securityMatcher(matcher(exchange -> Hosts.isAuthHost(exchange.getRequest(), endpoints)))
                .securityContextRepository(NoOpServerSecurityContextRepository.getInstance())
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .build();
    }

    @Bean
    @Order(2)
    public SecurityWebFilterChain bearerChain(ServerHttpSecurity http, TokenCheck tokenCheck, Refusals refusals) {
        return bearerOnly(http, tokenCheck, refusals)
                .securityMatcher(matcher(exchange -> BearerTokens.claimed(exchange.getRequest())
                        && !hasSessionCookie(exchange)))
                .build();
    }

    @Bean
    @Order(3)
    @ConditionalOnProperty(name = PROVIDER, havingValue = KEYCLOAK, matchIfMissing = true)
    public SecurityWebFilterChain sessionChain(ServerHttpSecurity http, TokenCheck tokenCheck, Refusals refusals) {
        return common(http, refusals)
                .csrf(csrf -> csrf
                        .csrfTokenRepository(CookieServerCsrfTokenRepository.withHttpOnlyFalse())
                        .csrfTokenRequestHandler(new ServerCsrfTokenRequestAttributeHandler())
                        .requireCsrfProtectionMatcher(new AndServerWebExchangeMatcher(
                                CsrfWebFilter.DEFAULT_CSRF_MATCHER, matcher(SecurityChains::hasSessionCookie)))
                        .accessDeniedHandler((exchange, denied) -> refusals.refuse(exchange, ErrorCode.AUTH_FORBIDDEN)))
                .addFilterAt(new TokenCheckWebFilter(tokenCheck, refusals, SESSION_TOKENS),
                        SecurityWebFiltersOrder.AUTHORIZATION)
                .build();
    }

    @Bean
    @Order(3)
    @ConditionalOnProperty(name = PROVIDER, havingValue = "firebase")
    public SecurityWebFilterChain firebaseChain(ServerHttpSecurity http, TokenCheck tokenCheck, Refusals refusals) {
        return bearerOnly(http, tokenCheck, refusals).build();
    }

    /** No session and no CSRF: the request's own bearer is checked. */
    private static ServerHttpSecurity bearerOnly(ServerHttpSecurity http, TokenCheck tokenCheck, Refusals refusals) {
        return common(http, refusals)
                .securityContextRepository(NoOpServerSecurityContextRepository.getInstance())
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .addFilterAt(new TokenCheckWebFilter(tokenCheck, refusals, BEARER_TOKENS),
                        SecurityWebFiltersOrder.AUTHORIZATION);
    }

    private static ServerHttpSecurity common(ServerHttpSecurity http, Refusals refusals) {
        return http
                .headers(ServerHttpSecurity.HeaderSpec::disable)
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .logout(ServerHttpSecurity.LogoutSpec::disable)
                .requestCache(cache -> cache.requestCache(NoOpServerRequestCache.getInstance()))
                .exceptionHandling(handling -> handling
                        .authenticationEntryPoint((exchange, failure) -> refusals.refuse(exchange, ErrorCode.AUTH_REQUIRED))
                        .accessDeniedHandler((exchange, denied) -> refusals.refuse(exchange, ErrorCode.AUTH_FORBIDDEN)))
                .authorizeExchange(exchanges -> exchanges.anyExchange().permitAll());
    }

    static boolean hasSessionCookie(ServerWebExchange exchange) {
        return exchange.getRequest().getCookies().containsKey(SESSION_COOKIE);
    }

    private static ServerWebExchangeMatcher matcher(Predicate<ServerWebExchange> test) {
        return exchange -> test.test(exchange) ? MatchResult.match() : MatchResult.notMatch();
    }
}
