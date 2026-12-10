package com.elioo.appointment.core.security;

import java.util.Locale;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.authentication.ReactiveAuthenticationManagerResolver;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.SecurityWebFiltersOrder;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.oauth2.server.resource.authentication.ReactiveJwtAuthenticationConverterAdapter;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.ServerAuthenticationEntryPoint;
import org.springframework.security.web.server.authentication.AuthenticationWebFilter;
import org.springframework.security.web.server.authentication.ServerAuthenticationEntryPointFailureHandler;
import org.springframework.security.web.server.authentication.ServerAuthenticationFailureHandler;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;

import com.elioo.appointment.core.validation.ErrorCode;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * One security chain, configured by {@code elioo.security.mode} (GUIDE §6, decided: D4).
 *
 * <ul>
 *   <li>standard (default): Spring's resource server verifies the JWT locally (signature with the
 *       issuer's cached keys, expiry, issuer, audiences); no call per request.</li>
 *   <li>strict: standard plus {@link TokenRevocationCheck} on every request.</li>
 *   <li>trust-gateway: the gateway's identity header, for demos and PoCs only.</li>
 * </ul>
 *
 * <p>Health, info, the API docs and {@code /api/v<n>/<service>/public/**} are open. A route under a
 * role segment ({@code /api/v1/meds/doctor/…}) needs that role ({@code DOCTOR}), for every role in
 * {@code elioo.security.roles}; everything else is denied (accepted: P20). {@link RouteRoleCheck}
 * refuses to start a service with a route under an unconfigured role. Refusals answer in the
 * envelope (401 AUTH_REQUIRED, 403 AUTH_FORBIDDEN). Record-level checks (whose record is this?) are
 * the services' job: every read takes the caller's owner in its query.
 */
@Configuration
@EnableWebFluxSecurity
@EnableConfigurationProperties(SecurityProperties.class)
@Slf4j
public class SecurityConfig {

    private static final String[] OPEN_PATHS = {
        "/actuator/health", "/actuator/health/**", "/actuator/info",
        "/v3/api-docs", "/v3/api-docs/**", "/swagger-ui.html", "/swagger-ui/**", "/webjars/**"
    };

    /** Off unless the tenancy layer's {@code tenancy.properties} (or a test) turns it on (P51). */
    static final String TENANCY_ENABLED = "elioo.tenancy.enabled";

    static final String AUDIENCES = "spring.security.oauth2.resourceserver.jwt.audiences";

    @Bean
    public SecurityWebFilterChain securityWebFilterChain(ServerHttpSecurity http, SecurityProperties properties,
                                                         SecurityErrorWriter errorWriter,
                                                         ObjectProvider<TokenRevocationCheck> revocationCheck,
                                                         ObjectProvider<SecurityChainCustomizer> customizers,
                                                         ObjectProvider<ReactiveAuthenticationManagerResolver<ServerWebExchange>> issuerResolver,
                                                         Environment environment) {
        ServerAuthenticationEntryPoint entryPoint = (exchange, ex) -> errorWriter.write(exchange, ErrorCode.AUTH_REQUIRED);
        http.csrf(ServerHttpSecurity.CsrfSpec::disable)
            .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
            .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
            .logout(ServerHttpSecurity.LogoutSpec::disable)
            .authorizeExchange(exchanges -> {
                exchanges.pathMatchers(OPEN_PATHS).permitAll();
                exchanges.pathMatchers(rolePath(SecurityProperties.PUBLIC_SEGMENT)).permitAll();
                for (String role : properties.roles()) {
                    exchanges.pathMatchers(rolePath(role)).hasRole(SecurityProperties.authorityOf(role));
                }
                // Deny by default: a route whose role segment is no configured role is refused.
                exchanges.anyExchange().denyAll();
            })
            .exceptionHandling(handling -> handling
                .authenticationEntryPoint(entryPoint)
                .accessDeniedHandler((exchange, denied) -> errorWriter.write(exchange, ErrorCode.AUTH_FORBIDDEN)));

        SecurityMode mode = properties.mode();
        if (mode == SecurityMode.TRUST_GATEWAY) {
            log.warn("elioo.security.mode=trust-gateway: identity is read from the {} header; never for production",
                properties.identityHeader());
            http.addFilterAt(trustGatewayFilter(properties, entryPoint), SecurityWebFiltersOrder.AUTHENTICATION);
        } else {
            // Without an audience, a token the same issuer minted for any other service would pass.
            String audiences = environment.getProperty(AUDIENCES);
            if (audiences == null || audiences.isBlank()) {
                throw new IllegalStateException("elioo.security.mode=" + mode.name().toLowerCase(Locale.ROOT)
                    + " needs " + AUDIENCES + " (JWT_AUDIENCE): the audience this service's tokens carry");
            }
            // The tenancy layer's resolver (realm-mode issuers, P51) takes the place of the one decoder; without it, as before.
            verifyJwt(http, properties, issuerResolver.getIfAvailable(), entryPoint, errorWriter,
                environment.getProperty(TENANCY_ENABLED, Boolean.class, false));
        }
        if (mode == SecurityMode.STRICT) {
            TokenRevocationCheck check = revocationCheck.getIfAvailable();
            if (check == null) {
                throw new IllegalStateException(
                    "elioo.security.mode=strict needs a TokenRevocationCheck bean: provide one, or use mode standard");
            }
            http.addFilterAfter(revocationFilter(check, entryPoint, errorWriter), SecurityWebFiltersOrder.AUTHENTICATION);
        }
        http.addFilterAfter(new CallerContextFilter(properties, errorWriter), SecurityWebFiltersOrder.AUTHENTICATION);
        // A layer's filters (the tenant admission, P51) come last: they see the caller, and a revoked token is already refused.
        customizers.orderedStream().forEach(customizer -> customizer.customize(http));
        log.info("Security mode: {}, roles: {}", mode, properties.roles());
        return http.build();
    }

    /** {@code /api/v<n>/<service>/<role>/**}: the role is the fourth path segment (GUIDE §6). */
    static String rolePath(String role) {
        return "/api/*/*/" + role + "/**";
    }

    private static void verifyJwt(ServerHttpSecurity http, SecurityProperties properties,
                                  ReactiveAuthenticationManagerResolver<ServerWebExchange> resolver,
                                  ServerAuthenticationEntryPoint entryPoint, SecurityErrorWriter errorWriter,
                                  boolean tenancy) {
        // The roles, the subject and, with tenancy on, the tenant claims (P51).
        KitJwtConverter converter = new KitJwtConverter(properties, tenancy);
        // A token that fails verification is the caller's problem: 401. The issuer being
        // unreachable is ours: 503, so a client does not loop through re-login. A failure that comes
        // with its own code (a realm the service has not heard of yet) is answered with that code.
        ServerAuthenticationFailureHandler failureHandler = (filterExchange, exception) ->
            exception instanceof CodedAuthenticationException coded
                ? errorWriter.write(filterExchange.getExchange(), coded.errorCode())
                : exception instanceof AuthenticationServiceException
                    ? errorWriter.write(filterExchange.getExchange(), ErrorCode.DOWNSTREAM_UNAVAILABLE)
                    : entryPoint.commence(filterExchange.getExchange(), exception);
        http.oauth2ResourceServer(resourceServer -> {
            resourceServer
                .authenticationEntryPoint(entryPoint)
                .authenticationFailureHandler(failureHandler);
            if (resolver != null) {
                resourceServer.authenticationManagerResolver(resolver);
            } else {
                resourceServer.jwt(jwt -> jwt.jwtAuthenticationConverter(new ReactiveJwtAuthenticationConverterAdapter(converter)));
            }
        });
    }

    private static AuthenticationWebFilter trustGatewayFilter(SecurityProperties properties,
                                                              ServerAuthenticationEntryPoint entryPoint) {
        ReactiveAuthenticationManager acceptAsIs = Mono::just;
        AuthenticationWebFilter filter = new AuthenticationWebFilter(acceptAsIs);
        filter.setServerAuthenticationConverter(
            new TrustGatewayAuthenticationConverter(properties.identityHeader(), properties.rolesHeader()));
        filter.setAuthenticationFailureHandler(new ServerAuthenticationEntryPointFailureHandler(entryPoint));
        return filter;
    }

    /**
     * Strict mode's check. A revoked token is 401; the check itself failing (its store down) is
     * 503, decided here, so the error never leaves the filter for Boot's default handling.
     */
    private static WebFilter revocationFilter(TokenRevocationCheck check, ServerAuthenticationEntryPoint entryPoint,
                                              SecurityErrorWriter errorWriter) {
        return (exchange, chain) -> ReactiveSecurityContextHolder.getContext()
            .map(SecurityContext::getAuthentication)
            .filter(JwtAuthenticationToken.class::isInstance)
            .cast(JwtAuthenticationToken.class)
            .flatMap(authentication -> check.isRevoked(authentication.getToken()))
            .map(revoked -> revoked ? Revocation.REVOKED : Revocation.LIVE)
            .defaultIfEmpty(Revocation.LIVE)
            .onErrorResume(e -> {
                log.error("Token revocation check failed at {}: {}", exchange.getRequest().getPath().value(),
                    e.getClass().getSimpleName(), e);
                return Mono.just(Revocation.UNKNOWN);
            })
            .flatMap(revocation -> switch (revocation) {
                case REVOKED -> entryPoint.commence(exchange, new InvalidBearerTokenException("Token revoked"));
                case UNKNOWN -> errorWriter.write(exchange, ErrorCode.DOWNSTREAM_UNAVAILABLE);
                case LIVE -> chain.filter(exchange);
            });
    }

    private enum Revocation { LIVE, REVOKED, UNKNOWN }
}
