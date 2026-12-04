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
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;

import com.elioo.flags.api.StaticTokenFilter;
import com.elioo.flags.console.ConsoleServletConfig;
import com.elioo.flags.core.security.SecurityErrorWriter;
import com.elioo.flags.core.validation.ErrorCode;

/**
 * The three security chains (§6).
 *
 * <p>Chains 1 ({@code /ff4j/**}, read token) and 2 ({@code /flags/registrations}, register token) are
 * stateless, with CSRF off and no sign-in: no token or a wrong one is 401 {@code AUTH_REQUIRED}, and
 * anything a valid token may not do is 404, the answer of a path that does not exist.
 *
 * <p>Chain 3 (§6): everything that is not the flags API. Form sign-in over the local accounts with a
 * session; anonymous requests go to {@code /login}. Only {@code /actuator/health} and the sign-in
 * page are open. CSRF tokens guard our own pages; ff4j's console, whose pages carry none, is
 * exempt here and protected by an origin check instead.
 */
@Configuration
public class SecurityConfig {

    private static final int BCRYPT_COST = 12;
    private static final String LOGIN = "/login";
    private static final String READ = "FLAGS_READ";
    private static final String REGISTER = "FLAGS_REGISTER";
    private static final int NOT_FOUND = 404;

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

    /** Chain 2: client registration. Only {@code POST} with a register token passes; any other method is 404. */
    @Bean
    @Order(2)
    public SecurityFilterChain registrationChain(HttpSecurity http, FlagsServerProperties properties,
            SecurityErrorWriter errors) {
        PathPatternRequestMatcher.Builder paths = PathPatternRequestMatcher.withDefaults();
        http.securityMatcher(paths.matcher("/flags/registrations"))
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers(paths.matcher(HttpMethod.POST, "/flags/registrations")).hasAuthority(REGISTER)
                        .anyRequest().denyAll());
        return tokenChain(http, new StaticTokenFilter(properties.registerTokens(), REGISTER), errors);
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
    @Order(3)
    public SecurityFilterChain consoleChain(HttpSecurity http) {
        PathPatternRequestMatcher.Builder paths = PathPatternRequestMatcher.withDefaults();
        http.authorizeHttpRequests(requests -> requests
                        .requestMatchers(paths.matcher("/actuator/health"), paths.matcher(LOGIN)).permitAll()
                        .anyRequest().authenticated())
                .formLogin(form -> form
                        .loginPage(LOGIN)
                        .defaultSuccessUrl(ConsoleServletConfig.CONSOLE_PATH + "/"))
                .logout(logout -> logout
                        .logoutRequestMatcher(paths.matcher(HttpMethod.POST, "/logout"))
                        .logoutSuccessUrl(LOGIN + "?logout"))
                .csrf(csrf -> csrf.ignoringRequestMatchers(paths.matcher(ConsoleServletConfig.CONSOLE_PATH + "/**")))
                .httpBasic(basic -> basic.disable())
                .headers(Customizer.withDefaults());
        return http.build();
    }
}
