package com.elioo.gateway.auth;

import java.net.URI;
import java.util.Optional;
import java.util.function.Predicate;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.web.server.SecurityWebFiltersOrder;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.oauth2.client.oidc.web.server.logout.OidcClientInitiatedServerLogoutSuccessHandler;
import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.server.ServerAuthorizationRequestRepository;
import org.springframework.security.oauth2.client.web.server.ServerOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.server.ServerOAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.authentication.logout.ServerLogoutSuccessHandler;
import org.springframework.security.web.server.authentication.logout.WebSessionServerLogoutHandler;
import org.springframework.security.web.server.context.NoOpServerSecurityContextRepository;
import org.springframework.security.web.server.csrf.CookieServerCsrfTokenRepository;
import org.springframework.security.web.server.csrf.CsrfToken;
import org.springframework.security.web.server.csrf.CsrfWebFilter;
import org.springframework.security.web.server.csrf.ServerCsrfTokenRequestAttributeHandler;
import org.springframework.security.web.server.savedrequest.NoOpServerRequestCache;
import org.springframework.security.web.server.util.matcher.AndServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher.MatchResult;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers;
import org.springframework.web.server.ServerWebExchange;

import com.elioo.gateway.auth.keycloak.CsrfCookieWebFilter;
import com.elioo.gateway.auth.keycloak.KeycloakEndpoints;
import com.elioo.gateway.auth.keycloak.KeycloakProperties;
import com.elioo.gateway.auth.keycloak.SessionTokenSource;
import com.elioo.gateway.core.validation.ErrorCode;
import com.elioo.gateway.edge.Hosts;
import com.elioo.gateway.error.Refusals;
import com.elioo.gateway.tenant.TenantGate;

import reactor.core.publisher.Mono;

/**
 * Spring Security's chains (P49), the first that matches serves the request:
 * <ol>
 *   <li>the auth host (Keycloak systems): no session, no CSRF, no token check; the allowlist has already
 *       chosen what reaches Keycloak, whose own headers and cookies pass untouched;</li>
 *   <li>{@code Authorization: Bearer} and no {@code SESSION} cookie (mobile, and every Firebase
 *       client): no session, no CSRF, the bearer is checked;</li>
 *   <li>everything else. On Keycloak systems the session chain (web sign-in, spec §5.4): sign-in at
 *       {@code /oauth2/authorization/keycloak} and {@code /login/oauth2/code/keycloak}, logout at
 *       {@code POST /logout}; the session's token is checked and relayed, and the client's own
 *       {@code Authorization} never is; an inactive token ends the session. CSRF applies to an unsafe
 *       method on a request that has a {@code SESSION} cookie (an anonymous request has no session to
 *       ride, bearer or not). On Firebase systems there are no sessions: the twin of chain 2.</li>
 * </ol>
 * In every chain Spring Security writes no headers (SecurityHeadersFilter owns them), there is no form
 * login, HTTP basic, login or logout page or saved request, and a refusal is the envelope: 401
 * {@code AUTH_REQUIRED} or 403 {@code AUTH_FORBIDDEN}, never a redirect to a login page. The decision
 * itself is {@link TokenCheckWebFilter}'s, so authorization lets every exchange through to it.
 */
@Configuration
public class SecurityChains {

    /** Spring Session's cookie. */
    public static final String SESSION_COOKIE = "SESSION";

    private static final String KEYCLOAK = "keycloak";
    private static final String PROVIDER = "elioo.gateway.auth.provider";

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
                .logout(ServerHttpSecurity.LogoutSpec::disable)
                .build();
    }

    @Bean
    @Order(2)
    public SecurityWebFilterChain bearerChain(ServerHttpSecurity http, TokenCheck tokenCheck, Refusals refusals,
            ObjectProvider<TenantGate> gate) {
        return bearerOnly(http, tokenCheck, refusals, gate)
                .securityMatcher(matcher(exchange -> BearerTokens.claimed(exchange.getRequest())
                        && !hasSessionCookie(exchange)))
                .build();
    }

    @Bean
    @Order(3)
    @ConditionalOnProperty(name = PROVIDER, havingValue = KEYCLOAK, matchIfMissing = true)
    public SecurityWebFilterChain sessionChain(ServerHttpSecurity http, TokenCheck tokenCheck, Refusals refusals,
            SessionTokenSource sessionTokens, ReactiveClientRegistrationRepository clientRegistrations,
            ServerOAuth2AuthorizedClientRepository authorizedClients,
            ServerOAuth2AuthorizationRequestResolver authorizationRequestResolver,
            ServerAuthorizationRequestRepository<OAuth2AuthorizationRequest> authorizationRequests,
            CookieServerCsrfTokenRepository csrfTokens, KeycloakProperties keycloak, ObjectProvider<TenantGate> gate,
            @Value("${elioo.tenancy.enabled:false}") boolean tenancy) {
        return common(http, refusals)
                .oauth2Login(login -> login
                        .clientRegistrationRepository(clientRegistrations)
                        .authorizedClientRepository(authorizedClients)
                        .authorizationRequestResolver(authorizationRequestResolver)
                        .authorizationRequestRepository(authorizationRequests)
                        // Keycloak unusable at the callback (userinfo, or the ID token's key set) says nothing
                        // about the user: the error handler answers 503, never 401.
                        .authenticationFailureHandler((exchange, failure) -> authServerDown(failure)
                                .<Mono<Void>>map(Mono::error)
                                .orElseGet(() -> refusals.refuse(exchange.getExchange(), ErrorCode.AUTH_REQUIRED))))
                .csrf(csrf -> csrf
                        .csrfTokenRepository(csrfTokens)
                        // Plain, not XOR-masked: the web app echoes the cookie's value as it is.
                        .csrfTokenRequestHandler(new HeaderOnlyCsrfHandler())
                        .requireCsrfProtectionMatcher(new AndServerWebExchangeMatcher(
                                CsrfWebFilter.DEFAULT_CSRF_MATCHER, matcher(SecurityChains::hasSessionCookie)))
                        .accessDeniedHandler((exchange, denied) -> refusals.refuse(exchange, ErrorCode.AUTH_FORBIDDEN)))
                .addFilterAfter(new CsrfCookieWebFilter(), SecurityWebFiltersOrder.CSRF)
                .logout(logout -> logout
                        .requiresLogout(ServerWebExchangeMatchers.pathMatchers(HttpMethod.POST, "/logout"))
                        .logoutHandler(handlers -> handlers.add(new WebSessionServerLogoutHandler()))
                        .logoutSuccessHandler(rpInitiatedLogout(clientRegistrations, keycloak, tenancy)))
                .addFilterAt(new TokenCheckWebFilter(tokenCheck, refusals, sessionTokens,
                        gate.getIfAvailable(() -> TenantGate.OFF)),
                        SecurityWebFiltersOrder.AUTHORIZATION)
                .build();
    }

    /**
     * Off to Keycloak's end-session endpoint (of the session's realm) with the ID token as hint; Keycloak then sends
     * the browser to {@code /}. With tenancy on (R18) that is {@code /} on the host the logout came to, which
     * Spring Security expands from the request ({@code {baseHost}{basePort}}), with the public base URL's scheme
     * since TLS ends at the ingress.
     */
    private static ServerLogoutSuccessHandler rpInitiatedLogout(ReactiveClientRegistrationRepository clientRegistrations,
            KeycloakProperties keycloak, boolean tenancy) {
        String home = tenancy
                ? keycloak.publicBaseUrl().getScheme() + "://{baseHost}{basePort}/"
                : keycloak.publicBaseUrl().toString().replaceAll("/+$", "") + "/";
        OidcClientInitiatedServerLogoutSuccessHandler handler =
                new OidcClientInitiatedServerLogoutSuccessHandler(clientRegistrations);
        handler.setPostLogoutRedirectUri(home);
        // No signed-in session, or its registration is gone (nothing to end at Keycloak): straight home.
        handler.setLogoutSuccessUrl(URI.create(tenancy ? "/" : home));
        return handler;
    }

    @Bean
    @Order(3)
    @ConditionalOnProperty(name = PROVIDER, havingValue = "firebase")
    public SecurityWebFilterChain firebaseChain(ServerHttpSecurity http, TokenCheck tokenCheck, Refusals refusals,
            ObjectProvider<TenantGate> gate) {
        return bearerOnly(http, tokenCheck, refusals, gate).build();
    }

    /** No session and no CSRF: the request's own bearer is checked. */
    private static ServerHttpSecurity bearerOnly(ServerHttpSecurity http, TokenCheck tokenCheck, Refusals refusals,
            ObjectProvider<TenantGate> gate) {
        return common(http, refusals)
                .securityContextRepository(NoOpServerSecurityContextRepository.getInstance())
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .logout(ServerHttpSecurity.LogoutSpec::disable)
                .addFilterAt(new TokenCheckWebFilter(tokenCheck, refusals, BEARER_TOKENS,
                        gate.getIfAvailable(() -> TenantGate.OFF)),
                        SecurityWebFiltersOrder.AUTHORIZATION);
    }

    private static ServerHttpSecurity common(ServerHttpSecurity http, Refusals refusals) {
        return http
                .headers(ServerHttpSecurity.HeaderSpec::disable)
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .requestCache(cache -> cache.requestCache(NoOpServerRequestCache.getInstance()))
                .exceptionHandling(handling -> handling
                        .authenticationEntryPoint((exchange, failure) -> refusals.refuse(exchange, ErrorCode.AUTH_REQUIRED))
                        .accessDeniedHandler((exchange, denied) -> refusals.refuse(exchange, ErrorCode.AUTH_FORBIDDEN)))
                .authorizeExchange(exchanges -> exchanges.anyExchange().permitAll());
    }

    /**
     * The token comes from the {@code X-XSRF-TOKEN} header only. Spring's default reads the form's
     * {@code _csrf} first, which consumes the body of a proxied form post (a 500, and past the body
     * limit). The gateway's own {@code POST /logout} is not proxied, so there the form is read too.
     */
    static final class HeaderOnlyCsrfHandler extends ServerCsrfTokenRequestAttributeHandler {

        private static final String HEADER = "X-XSRF-TOKEN";

        @Override
        public Mono<String> resolveCsrfTokenValue(ServerWebExchange exchange, CsrfToken csrfToken) {
            if (isLogout(exchange)) {
                return super.resolveCsrfTokenValue(exchange, csrfToken);
            }
            return Mono.justOrEmpty(exchange.getRequest().getHeaders().getFirst(HEADER));
        }

        private static boolean isLogout(ServerWebExchange exchange) {
            return HttpMethod.POST.equals(exchange.getRequest().getMethod())
                    && "/logout".equals(exchange.getRequest().getPath().value());
        }
    }

    static boolean hasSessionCookie(ServerWebExchange exchange) {
        return exchange.getRequest().getCookies().containsKey(SESSION_COOKIE);
    }

    /** Spring Security wraps a failed userinfo call in an authentication failure; the cause says the auth server was down. */
    private static Optional<AuthServerUnavailableException> authServerDown(Throwable failure) {
        Throwable c = failure;
        for (int depth = 0; c != null && depth < 16; depth++) {
            if (c instanceof AuthServerUnavailableException down) {
                return Optional.of(down);
            }
            c = c.getCause() == c ? null : c.getCause();
        }
        return Optional.empty();
    }

    private static ServerWebExchangeMatcher matcher(Predicate<ServerWebExchange> test) {
        return exchange -> test.test(exchange) ? MatchResult.match() : MatchResult.notMatch();
    }
}
