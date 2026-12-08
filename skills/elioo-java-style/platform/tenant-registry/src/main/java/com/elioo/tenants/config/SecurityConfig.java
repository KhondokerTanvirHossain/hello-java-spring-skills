package com.elioo.tenants.config;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtDecoderInitializationException;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.SupplierJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.security.web.firewall.RequestRejectedHandler;
import org.springframework.web.filter.OncePerRequestFilter;

import com.elioo.tenants.console.ConsoleUserFilter;
import com.elioo.tenants.console.RealmRolesMapper;
import com.elioo.tenants.core.security.SecurityErrorWriter;
import com.elioo.tenants.core.validation.ErrorCode;

/**
 * The registry's security (GUIDE §6, §17; T§5.5): the role {@code platform-admin}, from {@code realm_access.roles} of the
 * platform realm, guards everything; only {@code /actuator/health} is open.
 *
 * <ul>
 *   <li>{@code /api/**}: a bearer token, verified as a resource server (issuer {@code REGISTRY_JWT_ISSUER_URI}, audience {@code REGISTRY_JWT_AUDIENCE}); every
 *       path needs {@code ROLE_PLATFORM-ADMIN}. Stateless, CSRF off (no cookie authenticates a call). 401
 *       {@code AUTH_REQUIRED}, 403 {@code AUTH_FORBIDDEN}, and 503 while the issuer cannot be reached, all in the
 *       envelope.</li>
 *   <li>Everything else: the health endpoint is open; any other {@code /actuator} path is 404, whatever the exposure
 *       setting says; all the rest is denied. The console's chain (sign-in at the identity provider) replaces this one's
 *       denial for its own paths.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "elioo.tenant-registry.run-mode", havingValue = "SERVICE", matchIfMissing = true)
@EnableWebSecurity
class SecurityConfig {

    static final String ROLE = "PLATFORM-ADMIN";
    static final String HEALTH = "/actuator/health";
    static final String ISSUER = "spring.security.oauth2.resourceserver.jwt.issuer-uri";
    static final String AUDIENCES = "spring.security.oauth2.resourceserver.jwt.audiences";

    @Bean
    @Order(1)
    SecurityFilterChain apiChain(HttpSecurity http, SecurityErrorWriter errorWriter, ObjectProvider<JwtDecoder> jwtDecoder)
            throws Exception {
        AuthenticationEntryPoint entryPoint = (request, response, ex) -> errorWriter.write(request, response, ErrorCode.AUTH_REQUIRED);
        AccessDeniedHandler denied = (request, response, ex) -> errorWriter.write(request, response, ErrorCode.AUTH_FORBIDDEN);
        // A token that fails verification is the caller's problem: 401. The issuer being unreachable is ours: 503, so a
        // client does not loop through sign-in. Spring's default handler rethrows that case, and it would leave as a 500.
        AuthenticationFailureHandler failure = (request, response, exception) -> {
            if (exception instanceof AuthenticationServiceException) {
                errorWriter.write(request, response, ErrorCode.DOWNSTREAM_UNAVAILABLE);
            } else {
                entryPoint.commence(request, response, exception);
            }
        };
        JwtDecoder decoder = jwtDecoder.getObject();
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(new RealmRolesMapper());
        http.securityMatcher("/api/**")
                .csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(requests -> requests.anyRequest().hasRole(ROLE))
                .exceptionHandling(handling -> handling.authenticationEntryPoint(entryPoint).accessDeniedHandler(denied))
                .oauth2ResourceServer(resourceServer -> resourceServer
                        .authenticationEntryPoint(entryPoint)
                        .accessDeniedHandler(denied)
                        .withObjectPostProcessor(new ObjectPostProcessor<BearerTokenAuthenticationFilter>() {
                            @Override
                            public <O extends BearerTokenAuthenticationFilter> O postProcess(O filter) {
                                filter.setAuthenticationFailureHandler(failure);
                                return filter;
                            }
                        })
                        .jwt(jwt -> jwt.decoder(issuerFailureIsServiceError(decoder))
                                .jwtAuthenticationConverter(converter)))
                .addFilterAfter(new ConsoleUserFilter(), BearerTokenAuthenticationFilter.class);
        return http.build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain otherChain(HttpSecurity http, SecurityErrorWriter errorWriter) throws Exception {
        http.csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers(HEALTH, HEALTH + "/**").permitAll()
                        .anyRequest().denyAll())
                .exceptionHandling(handling -> handling
                        .authenticationEntryPoint((request, response, ex) -> errorWriter.write(request, response, ErrorCode.AUTH_REQUIRED))
                        .accessDeniedHandler((request, response, ex) -> errorWriter.write(request, response, ErrorCode.AUTH_FORBIDDEN)))
                .addFilterBefore(new OnlyHealthOfActuator(errorWriter), AuthorizationFilter.class);
        return http.build();
    }

    /**
     * The decoder of the platform realm's tokens: signature by the issuer's cached keys, expiry, issuer and audience
     * (GUIDE §6). Both settings are required, so a service without an issuer or an audience does not start: without
     * an audience, a token the same issuer minted for another service would pass. The issuer is looked up on first use.
     */
    @Bean
    JwtDecoder registryJwtDecoder(Environment environment) {
        String issuer = environment.getProperty(ISSUER);
        if (issuer == null || issuer.isBlank()) {
            throw new IllegalStateException("REGISTRY_JWT_ISSUER_URI is required: the issuer of the platform realm, whose"
                    + " tokens the API verifies");
        }
        String audience = environment.getProperty(AUDIENCES);
        if (audience == null || audience.isBlank()) {
            throw new IllegalStateException("REGISTRY_JWT_AUDIENCE is required: the audience the platform realm's tokens"
                    + " carry for this service (" + AUDIENCES + ")");
        }
        return new SupplierJwtDecoder(() -> {
            NimbusJwtDecoder decoder = NimbusJwtDecoder.withIssuerLocation(issuer).build();
            decoder.setJwtValidator(TokenValidators.of(issuer, audience));
            return decoder;
        });
    }

    /** A request the firewall refuses (a path that is not normalised) is 400 in the envelope. */
    @Bean
    RequestRejectedHandler requestRejectedHandler(SecurityErrorWriter errorWriter) {
        return (request, response, rejected) -> errorWriter.reject(request, response);
    }

    /**
     * Boot's issuer-uri decoder looks the issuer up on first use and wraps a failure in an exception Spring's resource
     * server does not translate. As a {@link JwtException} it is the issuer being unreachable: 503 above.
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

    /** Every {@code /actuator} path but health is 404: nothing else is served, even if an endpoint were exposed by mistake. */
    private static final class OnlyHealthOfActuator extends OncePerRequestFilter {

        private final SecurityErrorWriter errorWriter;

        OnlyHealthOfActuator(SecurityErrorWriter errorWriter) {
            this.errorWriter = errorWriter;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            String path = request.getRequestURI();
            boolean actuator = path.equals("/actuator") || path.startsWith("/actuator/");
            boolean health = path.equals(HEALTH) || path.startsWith(HEALTH + "/");
            if (actuator && !health) {
                errorWriter.respondStatus(request, response, HttpServletResponse.SC_NOT_FOUND);
                return;
            }
            chain.doFilter(request, response);
        }
    }
}
