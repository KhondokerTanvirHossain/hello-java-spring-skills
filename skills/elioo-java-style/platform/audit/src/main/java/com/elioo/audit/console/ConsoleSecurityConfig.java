package com.elioo.audit.console;

import java.io.IOException;
import java.util.Locale;
import java.util.Map;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authorization.AuthorityAuthorizationManager;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService;
import org.springframework.security.oauth2.client.oidc.web.logout.OidcClientInitiatedLogoutSuccessHandler;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.View;
import org.springframework.web.util.WebUtils;
import org.thymeleaf.spring6.view.ThymeleafViewResolver;

import lombok.extern.slf4j.Slf4j;

/**
 * The console's security (GUIDE §6, §17).
 *
 * <p>On ({@code elioo.audit.console.enabled}, the default): {@code oauth2Login} with registration
 * {@code keycloak} (and, in tenancy mode, {@code tenant-<slug>}, checked by {@link TenantSignInCheck}); every path
 * but {@code /actuator/health} needs {@code ROLE_AUDITOR} (in tenancy mode also {@code ROLE_PLATFORM-AUDITOR}; with tenancy
 * off that role means nothing), which {@link RealmRolesMapper} reads from the ID token; {@link ConsoleScope} then says whose rows. A signed-in user without it gets 403 with
 * {@code refused.html} and, once per session, a {@code SIGN_IN_REFUSED} row. CSRF is on. The session cookie
 * is {@code HttpOnly}, {@code Secure} by setting and {@code SameSite=Lax} (the redirect back from the
 * identity provider is cross-site), and ends after the idle time: all in {@code application.properties}.
 * Pages are denied framing, sniffing and every script and style that is not the service's own file.
 *
 * <p>Off: no sign-in exists, and every path but the health endpoint is 404.
 *
 * <p>The client registration is a bean in every run mode, though only the service run uses it: it is read on
 * first use ({@link KeycloakRegistrations}), and Boot's own, which reads the endpoints at start, steps aside.
 */
@Configuration(proxyBeanMethods = false)
public class ConsoleSecurityConfig {

    static final String LOGIN_PATH = "/oauth2/authorization/" + KeycloakRegistrations.REGISTRATION_ID;
    static final String HEALTH = "/actuator/health";
    /** Set on a session to the subject whose refusal is recorded, so a refused user's every click is not a row. */
    static final String REFUSAL_RECORDED = ConsoleSecurityConfig.class.getName() + ".REFUSAL_RECORDED";
    /** Nothing inline, nothing from elsewhere; the page cannot be framed, and a form posts only home. */
    static final String CONTENT_SECURITY_POLICY = "default-src 'none'; script-src 'self'; style-src 'self'; "
            + "img-src 'self'; font-src 'self'; connect-src 'self'; form-action 'self'; frame-ancestors 'none'; "
            + "base-uri 'none'";

    @Bean
    public ClientRegistrationRepository clientRegistrationRepository(Environment environment) {
        return new KeycloakRegistrations(environment);
    }

    /** The service run's web side: absent in a run mode, which has no web context. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @EnableWebSecurity
    @Slf4j
    static class Web {

        @Bean
        @ConditionalOnProperty(name = "elioo.audit.console.enabled", havingValue = "true", matchIfMissing = true)
        SecurityFilterChain consoleChain(HttpSecurity http, ClientRegistrationRepository registrations,
                ConsoleAuditor auditor, ThymeleafViewResolver views, Environment environment) throws Exception {
            boolean tenancy = tenancy(environment);
            OidcClientInitiatedLogoutSuccessHandler logout = new OidcClientInitiatedLogoutSuccessHandler(registrations);
            logout.setPostLogoutRedirectUri("{baseUrl}/");
            http.authorizeHttpRequests(requests -> requests
                            .requestMatchers(HEALTH, HEALTH + "/**").permitAll()
                            .anyRequest().access(auditors(tenancy)))
                    .oauth2Login(login -> login
                            .loginPage(LOGIN_PATH)
                            .userInfoEndpoint(userInfo -> userInfo
                                    .oidcUserService(new TenantSignInCheck(new OidcUserService(), auditor))
                                    .userAuthoritiesMapper(new RealmRolesMapper()))
                            .failureHandler(Web::signInFailed))
                    .logout(out -> out.logoutSuccessHandler(logout))
                    .csrf(Customizer.withDefaults())
                    .exceptionHandling(handling -> handling.accessDeniedHandler(new RefusedHandler(auditor, views, tenancy)))
                    .headers(headers -> headers
                            .frameOptions(frame -> frame.deny())
                            .contentTypeOptions(Customizer.withDefaults())
                            .contentSecurityPolicy(csp -> csp.policyDirectives(CONTENT_SECURITY_POLICY))
                            .referrerPolicy(referrer -> referrer.policy(ReferrerPolicy.NO_REFERRER)));
            return http.build();
        }

        @Bean
        @ConditionalOnProperty(name = "elioo.audit.console.enabled", havingValue = "true", matchIfMissing = true)
        SignInAuditListener signInAuditListener(ConsoleAuditor auditor, Environment environment) {
            return new SignInAuditListener(auditor, tenancy(environment));
        }

        private static boolean tenancy(Environment environment) {
            return environment.getProperty("elioo.audit.tenancy.enabled", Boolean.class, false);
        }

        /** {@code ROLE_AUDITOR}; with tenancy on also the platform-auditor. With it off the latter means nothing. */
        private static AuthorizationManager<RequestAuthorizationContext> auditors(boolean tenancy) {
            return tenancy ? AuthorityAuthorizationManager.hasAnyRole("AUDITOR", "PLATFORM-AUDITOR")
                    : AuthorityAuthorizationManager.hasRole("AUDITOR");
        }

        @Bean
        @ConditionalOnProperty(name = "elioo.audit.console.enabled", havingValue = "false")
        SecurityFilterChain consoleOffChain(HttpSecurity http) throws Exception {
            http.csrf(AbstractHttpConfigurer::disable)
                    .authorizeHttpRequests(requests -> requests.anyRequest().permitAll())
                    .addFilterBefore(new NotFoundExceptHealth(), AuthorizationFilter.class);
            return http.build();
        }

        /** The sign-in failed (a code the provider refused, a token that did not verify): 401, and no detail. */
        private static void signInFailed(HttpServletRequest request, HttpServletResponse response,
                AuthenticationException failure) throws IOException {
            log.warn("Console sign-in failed, {}", failure.getClass().getSimpleName());
            response.setStatus(HttpStatus.UNAUTHORIZED.value());
            response.setContentType("text/plain;charset=UTF-8");
            response.getWriter().write("Sign-in failed.");
        }
    }

    /** With the console off, nothing but the health endpoint is served. */
    static final class NotFoundExceptHealth extends OncePerRequestFilter {

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            String path = request.getRequestURI();
            if (path.equals(HEALTH) || path.startsWith(HEALTH + "/")) {
                chain.doFilter(request, response);
            } else {
                response.setStatus(HttpStatus.NOT_FOUND.value());
            }
        }
    }

    /**
     * 403 for a signed-in user. Without the auditor role it is a refused sign-in: one {@code SIGN_IN_REFUSED}
     * row per session, written before the page is, then {@code refused.html}. A failed CSRF check is also a 403
     * but is no refusal of a person, and has no page.
     */
    static final class RefusedHandler implements AccessDeniedHandler {

        private final ConsoleAuditor auditor;
        private final ThymeleafViewResolver views;
        private final boolean tenancy;

        RefusedHandler(ConsoleAuditor auditor, ThymeleafViewResolver views, boolean tenancy) {
            this.auditor = auditor;
            this.views = views;
            this.tenancy = tenancy;
        }

        @Override
        public void handle(HttpServletRequest request, HttpServletResponse response,
                AccessDeniedException denied) throws IOException, ServletException {
            Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
            if (denied instanceof CsrfException || authentication == null) {
                response.setStatus(HttpStatus.FORBIDDEN.value());
                return;
            }
            if (!ConsoleActors.isAuditor(authentication, tenancy)) {
                recordOnce(request, authentication);
            }
            response.setStatus(HttpStatus.FORBIDDEN.value());
            try {
                View refused = views.resolveViewName("refused", Locale.ROOT);
                refused.render(Map.of(), request, response);
            } catch (IOException | ServletException | RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new ServletException(e);
            }
        }

        /** One row per session per refused subject: a different user signing in on the same session is a new refusal. */
        private void recordOnce(HttpServletRequest request, Authentication authentication) {
            HttpSession session = request.getSession();
            String actor = ConsoleActors.actor(authentication);
            synchronized (WebUtils.getSessionMutex(session)) {
                if (!actor.equals(session.getAttribute(REFUSAL_RECORDED))) {
                    auditor.record(ConsoleAuditor.Action.SIGN_IN_REFUSED, actor,
                            ConsoleActors.roles(authentication), null, Map.of());
                    session.setAttribute(REFUSAL_RECORDED, actor);
                }
            }
        }
    }
}
