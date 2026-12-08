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
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.client.oidc.web.logout.OidcClientInitiatedLogoutSuccessHandler;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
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
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.firewall.RequestRejectedHandler;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy;
import org.springframework.web.filter.OncePerRequestFilter;

import com.elioo.tenants.console.ConsoleUserFilter;
import com.elioo.tenants.console.KeycloakRegistrations;
import com.elioo.tenants.console.OidcRealmRoles;
import com.elioo.tenants.console.RealmRolesMapper;
import com.elioo.tenants.core.security.SecurityErrorWriter;
import com.elioo.tenants.core.validation.ErrorCode;

import lombok.extern.slf4j.Slf4j;

/**
 * The registry's security (GUIDE §6, §17; T§5.5): the role {@code platform-admin}, from {@code realm_access.roles} of the
 * platform realm, guards everything; only {@code /actuator/health} is open.
 *
 * <ul>
 *   <li>{@code /api/**}: a bearer token, verified as a resource server (issuer {@code REGISTRY_JWT_ISSUER_URI}, audience {@code REGISTRY_JWT_AUDIENCE}); every
 *       path needs {@code ROLE_PLATFORM-ADMIN}. Stateless, CSRF off (no cookie authenticates a call). 401
 *       {@code AUTH_REQUIRED}, 403 {@code AUTH_FORBIDDEN}, and 503 while the issuer cannot be reached, all in the
 *       envelope.</li>
 *   <li>The console ({@code /tenants/**} and the sign-in paths): {@link #consoleChain}.</li>
 *   <li>Everything else: the health endpoint is open; any other {@code /actuator} path is 404, whatever the exposure
 *       setting says; all the rest is denied.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "elioo.tenant-registry.run-mode", havingValue = "SERVICE", matchIfMissing = true)
@EnableWebSecurity
@Slf4j
class SecurityConfig {

    static final String ROLE = "PLATFORM-ADMIN";
    static final String LOGIN_PATH = "/oauth2/authorization/" + KeycloakRegistrations.REGISTRATION_ID;
    /** Nothing inline, nothing from elsewhere; the page cannot be framed, and a form posts only home. */
    static final String CONTENT_SECURITY_POLICY = "default-src 'none'; script-src 'self'; style-src 'self'; "
            + "img-src 'self'; font-src 'self'; connect-src 'self'; form-action 'self'; frame-ancestors 'none'; "
            + "base-uri 'none'";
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

    /**
     * The console (T§5.5): platform admins sign in at the platform realm ({@code oauth2Login}, registration {@code keycloak}) and
     * need {@code ROLE_PLATFORM-ADMIN}, which {@link OidcRealmRoles} reads from the ID token. A session, CSRF on. It matches the
     * console's paths only, so {@code /api/**} stays the resource server's and everything else stays denied. A signed-in user
     * without the role, and a request without a CSRF token, are 403. Pages are denied framing, sniffing and every script
     * and style that is not the service's own file. The session cookie's settings are in {@code application.properties}.
     */
    @Bean
    @Order(2)
    SecurityFilterChain consoleChain(HttpSecurity http, ClientRegistrationRepository registrations) throws Exception {
        OidcClientInitiatedLogoutSuccessHandler logout = new OidcClientInitiatedLogoutSuccessHandler(registrations);
        logout.setPostLogoutRedirectUri("{baseUrl}/tenants");
        http.securityMatcher("/tenants", "/tenants/**", "/oauth2/**", "/login/**", "/logout")
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers("/oauth2/**", "/login/**").permitAll()
                        .anyRequest().hasRole(ROLE))
                .oauth2Login(login -> login
                        .loginPage(LOGIN_PATH)
                        .userInfoEndpoint(userInfo -> userInfo.userAuthoritiesMapper(new OidcRealmRoles()))
                        .failureHandler(SecurityConfig::signInFailed))
                .logout(out -> out.logoutSuccessHandler(logout))
                .csrf(Customizer.withDefaults())
                .exceptionHandling(handling -> handling.accessDeniedHandler(SecurityConfig::refused))
                .headers(headers -> headers
                        .frameOptions(frame -> frame.deny())
                        .contentTypeOptions(Customizer.withDefaults())
                        .contentSecurityPolicy(csp -> csp.policyDirectives(CONTENT_SECURITY_POLICY))
                        .referrerPolicy(referrer -> referrer.policy(ReferrerPolicy.NO_REFERRER)))
                .addFilterAfter(new ConsoleUserFilter(), AuthorizationFilter.class);
        return http.build();
    }

    /** The registration is read on first use; Boot's own, which reads the endpoints at start, is excluded. */
    @Bean
    ClientRegistrationRepository clientRegistrationRepository(Environment environment) {
        return new KeycloakRegistrations(environment);
    }

    /** The sign-in failed (a code the provider refused, a token that did not verify): 401, and no detail. */
    private static void signInFailed(HttpServletRequest request, HttpServletResponse response, AuthenticationException failure)
            throws IOException {
        log.warn("Console sign-in failed, {}", failure.getClass().getSimpleName());
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("text/plain;charset=UTF-8");
        response.getWriter().write("Sign-in failed.");
    }

    /** 403 for a signed-in user without the role, or a request without a valid CSRF token. */
    private static void refused(HttpServletRequest request, HttpServletResponse response, AccessDeniedException denied)
            throws IOException {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType("text/plain;charset=UTF-8");
        response.getWriter().write(denied instanceof CsrfException ? "Not allowed: the form expired." : "Not allowed.");
    }

    @Bean
    @Order(3)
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
