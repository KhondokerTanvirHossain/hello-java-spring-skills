package com.elioo.flags.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;

import com.elioo.flags.console.ConsoleServletConfig;

/**
 * Chain 3 (§6): everything that is not the flags API. Form sign-in over the local accounts with a
 * session; anonymous requests go to {@code /login}. Only {@code /actuator/health} and the sign-in
 * page are open. CSRF tokens guard our own pages; ff4j's console, whose pages carry none, is
 * exempt here and protected by an origin check instead.
 */
@Configuration
public class SecurityConfig {

    private static final int BCRYPT_COST = 12;
    private static final String LOGIN = "/login";

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(BCRYPT_COST);
    }

    @Bean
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
