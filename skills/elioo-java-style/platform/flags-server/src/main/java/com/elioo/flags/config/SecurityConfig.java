package com.elioo.flags.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.header.writers.DelegatingRequestMatcherHeaderWriter;
import org.springframework.security.web.header.writers.StaticHeadersWriter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.NegatedRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

import com.elioo.flags.account.AccountStateFilter;
import com.elioo.flags.account.ConsolePrincipal;
import com.elioo.flags.account.ConsoleUserMdcFilter;
import com.elioo.flags.account.ConsoleUsers;
import com.elioo.flags.account.SignInEvents;
import com.elioo.flags.api.BodyLimitFilter;
import com.elioo.flags.api.StaticTokenFilter;
import com.elioo.flags.console.ConsoleServletConfig;
import com.elioo.flags.console.OriginCheckFilter;
import com.elioo.flags.core.security.SecurityErrorWriter;
import com.elioo.flags.core.validation.ErrorCode;

/**
 * The four security chains (§6).
 *
 * <p>Chains 1 ({@code /ff4j/**}, read token), 2 ({@code /flags/registrations}, register token) and 3
 * ({@code /flags/tenants/**}, tenant token, T§5.7) are stateless, with CSRF off and no sign-in: no token or a wrong one is 401 {@code AUTH_REQUIRED}, and
 * anything a valid token may not do is 404, the answer of a path that does not exist.
 *
 * <p>Chain 4 (§6): everything that is not the flags API. Form sign-in over the local accounts with a
 * session; anonymous requests go to {@code /login}. Only {@code /actuator/health} and the sign-in
 * page are open. CSRF tokens guard our own pages; ff4j's console, whose pages carry none, is
 * exempt here and protected by an origin check instead. Every page answers with frame denial,
 * {@code nosniff} and a CSP that allows only this server (the console's also allows inline script
 * and style). Right after authentication, {@link ConsoleUserMdcFilter} names the signed-in user on
 * the request's log lines and {@link AccountStateFilter} applies the account's state as it is now
 * (disabled, or the password changed or reset since this session signed in: the session ends;
 * temporary password: the password page). Sign-ins are audited from
 * Spring Security's events, sign-outs by {@link SignInEvents} as a logout handler.
 */
@Configuration
public class SecurityConfig {

    private static final int BCRYPT_COST = 12;
    private static final String LOGIN = "/login";
    private static final String READ = "FLAGS_READ";
    private static final String REGISTER = "FLAGS_REGISTER";
    private static final String TENANT = "FLAGS_TENANT";
    private static final int NOT_FOUND = 404;
    private static final String CSP = "Content-Security-Policy";
    private static final String PAGE_CSP =
            "default-src 'self'; frame-ancestors 'none'; form-action 'self'; base-uri 'none'";
    /** ff4j's pages use inline scripts and styles, so the console alone allows them. */
    private static final String CONSOLE_CSP = "default-src 'self'; script-src 'self' 'unsafe-inline'; "
            + "style-src 'self' 'unsafe-inline'; img-src 'self' data:; frame-ancestors 'none'; "
            + "form-action 'self'; base-uri 'none'";

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(BCRYPT_COST);
    }

    /** Chain 1: the read API. Only the two GETs of §5.2 pass; every other path under {@code /ff4j/} is 404. */
    @Bean
    @Order(1)
    public SecurityFilterChain readChain(HttpSecurity http, FlagsServerProperties properties,
            SecurityErrorWriter errors) {
        PathPatternRequestMatcher.Builder paths = PathPatternRequestMatcher.withDefaults();
        http.securityMatcher(paths.matcher("/ff4j/**"))
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers(paths.matcher(HttpMethod.GET, "/ff4j/store/groups/*"),
                                paths.matcher(HttpMethod.GET, "/ff4j/propertyStore/properties")).hasAuthority(READ)
                        .anyRequest().denyAll());
        return tokenChain(http, new StaticTokenFilter(properties.readTokens(), READ), errors);
    }

    /**
     * Chain 2: client registration. Only {@code POST} with a register token passes; any other method is
     * 404. The body is capped ({@link BodyLimitFilter}) after authorization, so it is read only for a
     * caller that passed the token check.
     */
    @Bean
    @Order(2)
    public SecurityFilterChain registrationChain(HttpSecurity http, FlagsServerProperties properties,
            SecurityErrorWriter errors) {
        PathPatternRequestMatcher.Builder paths = PathPatternRequestMatcher.withDefaults();
        http.securityMatcher(paths.matcher("/flags/registrations"))
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers(paths.matcher(HttpMethod.POST, "/flags/registrations")).hasAuthority(REGISTER)
                        .anyRequest().denyAll())
                .addFilterAfter(new BodyLimitFilter(errors), AuthorizationFilter.class);
        return tokenChain(http, new StaticTokenFilter(properties.registerTokens(), REGISTER), errors);
    }

    /**
     * Chain 3: the tenant registry's API. {@code GET} and {@code PUT} of a tenant's overrides and
     * {@code DELETE} of the tenant, with a tenant token; any other path or method is 404. With no
     * tenant token configured nothing authenticates, so every request is 401. The body is capped
     * after authorization, as for registration.
     */
    @Bean
    @Order(3)
    public SecurityFilterChain tenantChain(HttpSecurity http, FlagsServerProperties properties,
            SecurityErrorWriter errors) {
        PathPatternRequestMatcher.Builder paths = PathPatternRequestMatcher.withDefaults();
        http.securityMatcher(paths.matcher("/flags/tenants/**"))
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers(paths.matcher(HttpMethod.GET, "/flags/tenants/*/overrides"),
                                paths.matcher(HttpMethod.PUT, "/flags/tenants/*/overrides"),
                                paths.matcher(HttpMethod.DELETE, "/flags/tenants/*")).hasAuthority(TENANT)
                        .anyRequest().denyAll())
                .addFilterAfter(new BodyLimitFilter(errors), AuthorizationFilter.class);
        return tokenChain(http, new StaticTokenFilter(properties.tenantTokens(), TENANT), errors);
    }

    private SecurityFilterChain tokenChain(HttpSecurity http, StaticTokenFilter tokens, SecurityErrorWriter errors) {
        http.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.disable())
                .formLogin(form -> form.disable())
                .httpBasic(basic -> basic.disable())
                .logout(logout -> logout.disable())
                .requestCache(cache -> cache.disable())
                .addFilterBefore(tokens, UsernamePasswordAuthenticationFilter.class)
                .exceptionHandling(handling -> handling
                        .authenticationEntryPoint((request, response, failure) -> {
                            response.setHeader("WWW-Authenticate", "Bearer");
                            errors.write(request, response, ErrorCode.AUTH_REQUIRED);
                        })
                        .accessDeniedHandler((request, response, denied) ->
                                errors.respondStatus(request, response, NOT_FOUND)));
        return http.build();
    }

    @Bean
    @Order(4)
    public SecurityFilterChain consoleChain(HttpSecurity http, SecurityErrorWriter errors, ConsoleUsers users,
            SignInEvents signInEvents) {
        PathPatternRequestMatcher.Builder paths = PathPatternRequestMatcher.withDefaults();
        RequestMatcher console = paths.matcher(ConsoleServletConfig.CONSOLE_PATH + "/**");
        http.authorizeHttpRequests(requests -> requests
                        .requestMatchers(paths.matcher("/actuator/health"), paths.matcher(LOGIN)).permitAll()
                        .anyRequest().authenticated())
                .sessionManagement(session -> session.addSessionAuthenticationStrategy(ConsolePrincipal.stampSession()))
                .formLogin(form -> form
                        .loginPage(LOGIN)
                        .defaultSuccessUrl(ConsoleServletConfig.CONSOLE_PATH + "/"))
                .logout(logout -> logout
                        .logoutRequestMatcher(paths.matcher(HttpMethod.POST, "/logout"))
                        .addLogoutHandler(signInEvents)
                        .logoutSuccessUrl(LOGIN + "?logout"))
                .csrf(csrf -> csrf.ignoringRequestMatchers(console))
                .addFilterBefore(new OriginCheckFilter(errors), CsrfFilter.class)
                .addFilterAfter(new ConsoleUserMdcFilter(), AnonymousAuthenticationFilter.class)
                .addFilterAfter(new AccountStateFilter(users), ConsoleUserMdcFilter.class)
                .httpBasic(basic -> basic.disable())
                .headers(headers -> headers
                        .frameOptions(frames -> frames.deny())
                        .contentTypeOptions(Customizer.withDefaults())
                        .addHeaderWriter(new DelegatingRequestMatcherHeaderWriter(console,
                                new StaticHeadersWriter(CSP, CONSOLE_CSP)))
                        .addHeaderWriter(new DelegatingRequestMatcherHeaderWriter(new NegatedRequestMatcher(console),
                                new StaticHeadersWriter(CSP, PAGE_CSP))));
        return http.build();
    }
}
