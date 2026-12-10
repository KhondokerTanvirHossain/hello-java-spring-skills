package com.elioo.appointment.core.security;

import java.io.IOException;
import java.util.Locale;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.core.env.Environment;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationManagerResolver;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtDecoderInitializationException;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.authentication.AuthenticationEntryPointFailureHandler;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.security.web.authentication.AuthenticationFilter;
import org.springframework.security.web.firewall.CompositeRequestRejectedHandler;
import org.springframework.security.web.firewall.ObservationMarkingRequestRejectedHandler;
import org.springframework.security.web.firewall.RequestRejectedHandler;
import org.springframework.web.filter.OncePerRequestFilter;

import com.elioo.appointment.core.validation.ErrorCode;

import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Tracer;
import lombok.extern.slf4j.Slf4j;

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
 *
 * <p>Stateless: no session, no saved request; every request authenticates itself. The filters this
 * chain adds ({@link CallerContextFilter}, strict mode's revocation check) are not beans, or the
 * servlet container would run them a second time, outside the chain. {@link CallerBaggageFilter}
 * is the one filter registered outside it, on purpose: right after the chain.
 */
@Configuration
@EnableWebSecurity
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
    public SecurityFilterChain securityFilterChain(HttpSecurity http, SecurityProperties properties,
                                                   SecurityErrorWriter errorWriter,
                                                   ObjectProvider<TokenRevocationCheck> revocationCheck,
                                                   ObjectProvider<JwtDecoder> jwtDecoder,
                                                   ObjectProvider<AuthenticationManagerResolver<HttpServletRequest>> issuerResolver,
                                                   ObjectProvider<SecurityChainCustomizer> customizers,
                                                   Environment environment) throws Exception {
        AuthenticationEntryPoint entryPoint = (request, response, ex) ->
            errorWriter.write(request, response, ErrorCode.AUTH_REQUIRED);
        AccessDeniedHandler accessDenied = (request, response, denied) ->
            errorWriter.write(request, response, ErrorCode.AUTH_FORBIDDEN);
        http.csrf(AbstractHttpConfigurer::disable)
            .httpBasic(AbstractHttpConfigurer::disable)
            .formLogin(AbstractHttpConfigurer::disable)
            .logout(AbstractHttpConfigurer::disable)
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(requests -> {
                requests.requestMatchers(OPEN_PATHS).permitAll();
                requests.requestMatchers(rolePath(SecurityProperties.PUBLIC_SEGMENT)).permitAll();
                for (String role : properties.roles()) {
                    requests.requestMatchers(rolePath(role)).hasRole(SecurityProperties.authorityOf(role));
                }
                // Deny by default: a route whose role segment is no configured role is refused.
                requests.anyRequest().denyAll();
            })
            .exceptionHandling(handling -> handling
                .authenticationEntryPoint(entryPoint)
                .accessDeniedHandler(accessDenied));

        SecurityMode mode = properties.mode();
        Class<? extends Filter> authentication;
        if (mode == SecurityMode.TRUST_GATEWAY) {
            log.warn("elioo.security.mode=trust-gateway: identity is read from the {} header; never for production",
                properties.identityHeader());
            http.addFilter(trustGatewayFilter(properties, entryPoint));
            authentication = AuthenticationFilter.class;
        } else {
            // Without an audience, a token the same issuer minted for any other service would pass.
            String audiences = environment.getProperty(AUDIENCES);
            if (audiences == null || audiences.isBlank()) {
                throw new IllegalStateException("elioo.security.mode=" + mode.name().toLowerCase(Locale.ROOT)
                    + " needs " + AUDIENCES + " (JWT_AUDIENCE): the audience this service's tokens carry");
            }
            boolean tenancy = environment.getProperty(TENANCY_ENABLED, Boolean.class, false);
            // The tenancy layer's resolver (realm-mode issuers, P51) takes the place of the one decoder; without it, as before.
            AuthenticationManagerResolver<HttpServletRequest> resolver = issuerResolver.getIfAvailable();
            verifyJwt(http, properties, resolver == null ? jwtDecoder.getObject() : null, resolver, entryPoint, accessDenied,
                errorWriter, tenancy);
            authentication = BearerTokenAuthenticationFilter.class;
        }
        // Right after authentication: every line after it carries userId, the refusals' included.
        http.addFilterAfter(new CallerContextFilter(properties, errorWriter), authentication);
        if (mode == SecurityMode.STRICT) {
            TokenRevocationCheck check = revocationCheck.getIfAvailable();
            if (check == null) {
                throw new IllegalStateException(
                    "elioo.security.mode=strict needs a TokenRevocationCheck bean: provide one, or use mode standard");
            }
            http.addFilterAfter(new RevocationFilter(check, entryPoint, errorWriter), CallerContextFilter.class);
        }
        // A layer's filters (the tenant admission, P51) come last: they see the caller, and a revoked token is already refused.
        for (SecurityChainCustomizer customizer : customizers.orderedStream().toList()) {
            customizer.customize(http);
        }
        log.info("Security mode: {}, roles: {}", mode, properties.roles());
        return http.build();
    }

    /**
     * The caller's {@code userId} baggage for the rest of the request, opened right after the security
     * chain (Boot runs it at {@link SecurityFilterProperties#DEFAULT_FILTER_ORDER}) has passed the
     * request on: inside the chain its scope would close out of order with Spring Security's span
     * ({@link CallerBaggageFilter}).
     */
    @Bean
    public FilterRegistrationBean<CallerBaggageFilter> callerBaggageFilter(ObjectProvider<Tracer> tracer,
                                                                          SecurityProperties properties) {
        FilterRegistrationBean<CallerBaggageFilter> registration =
            new FilterRegistrationBean<>(new CallerBaggageFilter(tracer, properties));
        registration.setOrder(SecurityFilterProperties.DEFAULT_FILTER_ORDER + 1);
        return registration;
    }

    /**
     * A request the firewall refuses (a path that is not normalised) is 400 in the envelope. Spring's
     * default handler sends an error the servlet container forwards to {@code /error}; this chain
     * denies {@code /error} like every unlisted path, so the client would get 401 instead.
     */
    @Bean
    public RequestRejectedHandler requestRejectedHandler(SecurityErrorWriter errorWriter,
                                                         ObjectProvider<ObservationRegistry> observations) {
        RequestRejectedHandler envelope = (request, response, rejected) -> errorWriter.reject(request, response);
        ObservationRegistry registry = observations.getIfAvailable(() -> ObservationRegistry.NOOP);
        return registry.isNoop() ? envelope
            : new CompositeRequestRejectedHandler(new ObservationMarkingRequestRejectedHandler(registry), envelope);
    }

    /** {@code /api/v<n>/<service>/<role>/**}: the role is the fourth path segment (GUIDE §6). */
    static String rolePath(String role) {
        return "/api/*/*/" + role + "/**";
    }

    private static void verifyJwt(HttpSecurity http, SecurityProperties properties, JwtDecoder decoder,
                                  AuthenticationManagerResolver<HttpServletRequest> resolver,
                                  AuthenticationEntryPoint entryPoint, AccessDeniedHandler accessDenied,
                                  SecurityErrorWriter errorWriter, boolean tenancy) {
        // The roles, the subject and, with tenancy on, the tenant claims (P51).
        Converter<Jwt, AbstractAuthenticationToken> toAuthentication = new KitJwtConverter(properties, tenancy);
        // A token that fails verification is the caller's problem: 401. The issuer being
        // unreachable is ours: 503, so a client does not loop through re-login. Spring's default
        // handler rethrows that case, and it would leave the chain as a 500. A failure that comes
        // with its own code (a realm the service has not heard of yet) is answered with that code.
        AuthenticationFailureHandler failureHandler = (request, response, exception) -> {
            if (exception instanceof CodedAuthenticationException coded) {
                errorWriter.write(request, response, coded.errorCode());
            } else if (exception instanceof AuthenticationServiceException) {
                errorWriter.write(request, response, ErrorCode.DOWNSTREAM_UNAVAILABLE);
            } else {
                entryPoint.commence(request, response, exception);
            }
        };
        http.oauth2ResourceServer(resourceServer -> {
            resourceServer
                .authenticationEntryPoint(entryPoint)
                .accessDeniedHandler(accessDenied)
                .withObjectPostProcessor(new ObjectPostProcessor<BearerTokenAuthenticationFilter>() {
                    @Override
                    public <O extends BearerTokenAuthenticationFilter> O postProcess(O filter) {
                        filter.setAuthenticationFailureHandler(failureHandler);
                        return filter;
                    }
                });
            if (resolver != null) {
                resourceServer.authenticationManagerResolver(resolver);
            } else {
                resourceServer.jwt(jwt -> jwt
                    .decoder(issuerFailureIsServiceError(decoder))
                    .jwtAuthenticationConverter(toAuthentication));
            }
        });
    }

    /**
     * Boot's issuer-uri decoder looks the issuer up on first use and wraps a failure in an exception
     * Spring's resource server does not translate; it would leave the chain as a 500. As a
     * {@link JwtException} it is the issuer being unreachable: 503 above.
     */
    private static JwtDecoder issuerFailureIsServiceError(JwtDecoder decoder) {
        return token -> {
            try {
                return decoder.decode(token);
            } catch (JwtDecoderInitializationException e) {
                throw new JwtException("The issuer cannot be reached", e);
            }
        };
    }

    private static AuthenticationFilter trustGatewayFilter(SecurityProperties properties,
                                                           AuthenticationEntryPoint entryPoint) {
        AuthenticationManager acceptAsIs = authentication -> authentication;
        AuthenticationFilter filter = new AuthenticationFilter(acceptAsIs,
            new TrustGatewayAuthenticationConverter(properties.identityHeader(), properties.rolesHeader()));
        // Go on down the chain; the default handler would redirect to a saved request.
        filter.setSuccessHandler((request, response, authentication) -> { });
        filter.setFailureHandler(new AuthenticationEntryPointFailureHandler(entryPoint));
        return filter;
    }

    /**
     * Strict mode's check. A revoked token is 401; the check itself failing (its store down) is
     * 503, decided here, so the error never leaves the chain for the last-resort 500.
     */
    private static final class RevocationFilter extends OncePerRequestFilter {

        private final TokenRevocationCheck check;
        private final AuthenticationEntryPoint entryPoint;
        private final SecurityErrorWriter errorWriter;

        RevocationFilter(TokenRevocationCheck check, AuthenticationEntryPoint entryPoint, SecurityErrorWriter errorWriter) {
            this.check = check;
            this.entryPoint = entryPoint;
            this.errorWriter = errorWriter;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            Authentication authentication = SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication();
            if (!(authentication instanceof JwtAuthenticationToken token)) {
                chain.doFilter(request, response);
                return;
            }
            boolean revoked;
            try {
                revoked = check.isRevoked(token.getToken());
            } catch (RuntimeException e) {
                log.error("Token revocation check failed at {}: {}", request.getRequestURI(), e.getClass().getSimpleName(), e);
                errorWriter.write(request, response, ErrorCode.DOWNSTREAM_UNAVAILABLE);
                return;
            }
            if (revoked) {
                entryPoint.commence(request, response, new InvalidBearerTokenException("Token revoked"));
                return;
            }
            chain.doFilter(request, response);
        }
    }
}
