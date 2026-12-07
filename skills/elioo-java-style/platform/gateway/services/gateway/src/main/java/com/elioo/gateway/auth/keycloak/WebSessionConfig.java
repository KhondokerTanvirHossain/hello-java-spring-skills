package com.elioo.gateway.auth.keycloak;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.web.server.csrf.CookieServerCsrfTokenRepository;
import org.springframework.web.server.session.CookieWebSessionIdResolver;
import org.springframework.web.server.session.WebSessionIdResolver;

import com.elioo.gateway.auth.SecurityChains;

/**
 * The browser's two cookies on a Keycloak system (spec §5.4). Sessions live in Redis (Spring Session; the
 * idle timeout is {@code spring.session.timeout}). Both cookies are built here rather than from Boot's
 * {@code server.reactive.session.cookie.*}, so that no environment value can weaken them; only
 * {@code Secure} can be turned off, for local http.
 * <ul>
 *   <li>{@code SESSION}: {@code HttpOnly}, {@code Secure}, {@code SameSite=Lax} (Strict would drop it on the
 *       return from Keycloak's sign-in page), path {@code /}, no {@code Max-Age} (gone with the browser).</li>
 *   <li>{@code XSRF-TOKEN}: readable by the web app, which echoes it in {@code X-XSRF-TOKEN}.</li>
 * </ul>
 */
@Configuration
@ConditionalOnProperty(name = "elioo.gateway.auth.provider", havingValue = "keycloak", matchIfMissing = true)
public class WebSessionConfig {

    public static final String CSRF_COOKIE = "XSRF-TOKEN";
    public static final String CSRF_HEADER = "X-XSRF-TOKEN";
    private static final String LAX = "Lax";
    private static final String ROOT = "/";

    @Bean
    public WebSessionIdResolver webSessionIdResolver(@Value("${elioo.gateway.session.cookie-secure:true}") boolean secure) {
        CookieWebSessionIdResolver resolver = new CookieWebSessionIdResolver();
        resolver.setCookieName(SecurityChains.SESSION_COOKIE);
        resolver.addCookieInitializer(cookie -> cookie.httpOnly(true).secure(secure).sameSite(LAX).path(ROOT));
        return resolver;
    }

    @Bean
    public CookieServerCsrfTokenRepository csrfTokenRepository(
            @Value("${elioo.gateway.session.cookie-secure:true}") boolean secure) {
        CookieServerCsrfTokenRepository repository = CookieServerCsrfTokenRepository.withHttpOnlyFalse();
        repository.setCookieName(CSRF_COOKIE);
        repository.setHeaderName(CSRF_HEADER);
        repository.setCookieCustomizer(cookie -> cookie.secure(secure).sameSite(LAX).path(ROOT));
        return repository;
    }
}
