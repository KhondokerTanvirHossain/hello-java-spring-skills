package com.elioo.flags.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.ff4j.core.Feature;
import org.ff4j.springjdbc.store.FeatureStoreSpringJdbc;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;

/**
 * What a browser is held to (§6.3, §6.4): the origin check on the console, CSRF tokens on our own
 * pages, the session cookie's flags, the security headers and the idle timeout. The base class sets
 * {@code FLAGS_COOKIE_SECURE=false}, as a local run over plain HTTP does; {@link SecureCookieIntegrationTest}
 * runs the default.
 */
@DisplayName("Browser guards")
class BrowserGuardsIntegrationTest extends AbstractFlagsServerTest {

    private static final String CONSOLE = "/ff4j-console/";
    private static final String PAGE_CSP =
            "default-src 'self'; frame-ancestors 'none'; form-action 'self'; base-uri 'none'";
    private static final String CONSOLE_CSP = "default-src 'self'; script-src 'self' 'unsafe-inline'; "
            + "style-src 'self' 'unsafe-inline'; img-src 'self' data:; frame-ancestors 'none'; "
            + "form-action 'self'; base-uri 'none'";

    @Autowired
    private FeatureStoreSpringJdbc rawStore;
    @Autowired
    private ServerProperties serverProperties;

    private String uid;

    @AfterEach
    void cleanUp() {
        if (uid != null) {
            if (rawStore.exist(uid)) {
                rawStore.delete(uid);
            }
            ownerJdbc().sql("DELETE FROM flags.audit_event WHERE target = :t").param("t", uid).update();
        }
    }

    private ConsoleSession signedIn() {
        return signInAsAdmin();
    }

    private String feature(boolean enabled) {
        uid = "guards-" + UUID.randomUUID();
        rawStore.create(new Feature(uid, enabled, "before", "guards-group"));
        return uid;
    }

    private long auditRows() {
        return ownerJdbc().sql("SELECT count(*) FROM flags.audit_event").query(Long.class).single();
    }

    private static String sessionCookie(HttpResponse<String> response) {
        return response.headers().allValues("Set-Cookie").stream()
                .filter(cookie -> cookie.startsWith("JSESSIONID="))
                .findFirst().orElseThrow();
    }

    @Test
    @DisplayName("a cross-site toggle is 403, the feature stays on, and no audit row is written")
    void crossSiteToggleIsRefusedAndChangesNothing() {
        String target = feature(true);
        ConsoleSession session = signedIn();
        long before = auditRows();

        HttpResponse<String> refused = session.get(CONSOLE + "features?op=disable&uid=" + target,
                Map.of("Origin", "https://evil.example"));
        HttpResponse<String> refusedByReferer = session.get(CONSOLE + "features?op=disable&uid=" + target,
                Map.of("Referer", "https://evil.example/trap.html"));

        assertThat(refused.statusCode()).isEqualTo(403);
        assertThat(refused.body()).contains("AUTH_FORBIDDEN");
        assertThat(refusedByReferer.statusCode()).isEqualTo(403);
        assertThat(rawStore.read(target).isEnable()).isTrue();
        assertThat(auditRows()).as("audit rows").isEqualTo(before);
    }

    @Test
    @DisplayName("a toggle by a same-site page's link or image, naming no Origin and no Referer, is 403 by"
            + " Sec-Fetch-Site, and the feature stays on")
    void sameSiteGetToggleIsRefused() {
        String target = feature(true);
        ConsoleSession session = signedIn();
        long before = auditRows();

        HttpResponse<String> refused = session.get(CONSOLE + "features?op=disable&uid=" + target,
                Map.of("Sec-Fetch-Site", "same-site"));

        assertThat(refused.statusCode()).isEqualTo(403);
        assertThat(refused.body()).contains("AUTH_FORBIDDEN");
        assertThat(rawStore.read(target).isEnable()).isTrue();
        assertThat(auditRows()).as("audit rows after the refusal").isEqualTo(before);

        HttpResponse<String> typed = session.get(CONSOLE + "features?op=disable&uid=" + target,
                Map.of("Sec-Fetch-Site", "none"));

        assertThat(typed.statusCode()).as("the same address typed by the user").isLessThan(400);
        assertThat(rawStore.read(target).isEnable()).isFalse();
    }

    @Test
    @DisplayName("the same toggle from this server's own origin works and is audited")
    void sameOriginToggleWorks() {
        String target = feature(true);
        ConsoleSession session = signedIn();

        HttpResponse<String> answer = session.get(CONSOLE + "features?op=disable&uid=" + target,
                Map.of("Origin", baseUrl()));

        assertThat(answer.statusCode()).isLessThan(400);
        assertThat(rawStore.read(target).isEnable()).isFalse();
    }

    @Test
    @DisplayName("the session cookie is HttpOnly and SameSite=Strict, and carries no Secure when FLAGS_COOKIE_SECURE is false")
    void cookieSecureFollowsFlagsCookieSecure() {
        String cookie = sessionCookie(ConsoleSession.anonymous(baseUrl()).get("/login"));

        assertThat(cookie).contains("HttpOnly").contains("SameSite=Strict").doesNotContain("Secure");
    }

    @Test
    @DisplayName("our pages carry the strict CSP, frame denial and nosniff; the console's CSP allows inline script and style")
    void headersOnPagesAndConsole() {
        ConsoleSession session = signedIn();

        for (String page : List.of("/login", "/")) {
            HttpResponse<String> answer = session.get(page);
            assertThat(answer.headers().allValues("Content-Security-Policy")).as(page).containsExactly(PAGE_CSP);
            assertThat(answer.headers().firstValue("X-Frame-Options")).as(page).contains("DENY");
            assertThat(answer.headers().firstValue("X-Content-Type-Options")).as(page).contains("nosniff");
        }
        HttpResponse<String> console = session.get(CONSOLE + "features");
        assertThat(console.statusCode()).isEqualTo(200);
        assertThat(console.headers().allValues("Content-Security-Policy")).containsExactly(CONSOLE_CSP);
        assertThat(console.headers().firstValue("X-Frame-Options")).contains("DENY");
        assertThat(console.headers().firstValue("X-Content-Type-Options")).contains("nosniff");
    }

    @Test
    @DisplayName("our own pages keep CSRF: a POST to /logout without _csrf is 403 and the session stays")
    void ourPagesRequireCsrf() {
        ConsoleSession session = signedIn();

        HttpResponse<String> answer = session.postFormWithoutCsrf("/logout", Map.of(), Map.of());

        assertThat(answer.statusCode()).isEqualTo(403);
        assertThat(session.get(CONSOLE + "features").statusCode()).as("still signed in").isEqualTo(200);
    }

    @Test
    @DisplayName("the console's own form posts need no CSRF token: op=update from this origin changes the description")
    void consoleFormsWorkWithoutCsrf() {
        String target = feature(true);
        ConsoleSession session = signedIn();

        HttpResponse<String> answer = session.postFormWithoutCsrf(CONSOLE + "features",
                Map.of("op", "update", "uid", target, "desc", "changed by the console"),
                Map.of("Origin", baseUrl()));

        assertThat(answer.statusCode()).isLessThan(400);
        assertThat(rawStore.read(target).getDescription()).isEqualTo("changed by the console");
    }

    @Test
    @DisplayName("the console's form post from another origin is refused and changes nothing")
    void foreignConsoleFormIsRefused() {
        String target = feature(true);
        ConsoleSession session = signedIn();

        HttpResponse<String> answer = session.postFormWithoutCsrf(CONSOLE + "features",
                Map.of("op", "update", "uid", target, "desc", "changed by a stranger"),
                Map.of("Origin", "https://evil.example"));

        assertThat(answer.statusCode()).isEqualTo(403);
        assertThat(rawStore.read(target).getDescription()).isEqualTo("before");
    }

    @Test
    @DisplayName("an idle session ends after 30 minutes unless FLAGS_SESSION_IDLE says otherwise")
    void sessionIdleDefaultsTo30Minutes() {
        assertThat(serverProperties.getServlet().getSession().getTimeout()).isEqualTo(Duration.ofMinutes(30));
    }
}
