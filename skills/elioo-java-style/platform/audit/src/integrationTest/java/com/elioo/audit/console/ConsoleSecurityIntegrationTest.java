package com.elioo.audit.console;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oidcLogin;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.event.AuthenticationSuccessEvent;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.oidc.authentication.OidcAuthorizationCodeAuthenticationProvider;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService;
import org.springframework.security.oauth2.client.userinfo.DefaultOAuth2UserService;
import org.springframework.security.oauth2.client.web.OAuth2LoginAuthenticationFilter;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.jwt.JwtDecoderFactory;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.context.WebApplicationContext;

import com.elioo.audit.AuditApplication;
import com.elioo.audit.AuditDatabase;
import com.elioo.audit.store.AuditEventStore;
import com.elioo.audit.store.StreamForkedException;

import io.micrometer.observation.ObservationRegistry;

/**
 * The console's security as the service runs it (GUIDE §17, §6): the real entry point, the real chain,
 * the real database; MockMvc with {@code oidcLogin()} stands in for the browser and the identity provider.
 */
@DisplayName("Console security")
class ConsoleSecurityIntegrationTest {

    private static final String PROBE = "/console-probe";
    private static final SimpleGrantedAuthority AUDITOR = new SimpleGrantedAuthority("ROLE_AUDITOR");
    /** The content security policy of every console page: nothing inline, nothing from elsewhere. */
    private static final String CSP = "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; "
            + "font-src 'self'; connect-src 'self'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'";

    private static ConfigurableApplicationContext context;
    private static MockMvc mvc;

    @BeforeAll
    static void startConsole() {
        context = start(true);
        mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) context).apply(springSecurity()).build();
    }

    @AfterAll
    static void stopConsole() {
        context.close();
    }

    private static ConfigurableApplicationContext start(boolean consoleEnabled) {
        return start(consoleEnabled, "true");
    }

    private static ConfigurableApplicationContext start(boolean consoleEnabled, String cookieSecure) {
        return start(consoleEnabled, cookieSecure, null);
    }

    /** @param sessionMax {@code AUDIT_SESSION_MAX}; null leaves the default */
    private static ConfigurableApplicationContext start(boolean consoleEnabled, String cookieSecure, String sessionMax) {
        List<String> args = new ArrayList<>(List.of(
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--AUDIT_COOKIE_SECURE=" + cookieSecure,
                "--spring.security.oauth2.client.provider.keycloak.issuer-uri=http://idp.invalid/realms/main",
                "--elioo.test.console-probe=true",
                "--elioo.audit.console.enabled=" + consoleEnabled,
                "--AUDIT_CONSOLE_CLIENT_SECRET=test-secret",
                "--spring.security.oauth2.client.provider.keycloak.authorization-uri=http://idp.invalid/auth",
                "--spring.security.oauth2.client.provider.keycloak.token-uri=http://idp.invalid/token",
                "--spring.security.oauth2.client.provider.keycloak.jwk-set-uri=http://idp.invalid/certs"));
        if (sessionMax != null) {
            args.add("--AUDIT_SESSION_MAX=" + sessionMax);
        }
        return AuditApplication.start(AuditDatabase.runArgs(args.toArray(String[]::new)));
    }

    private static String newSubject() {
        return "auditor-" + UUID.randomUUID();
    }

    /** The console stream's rows for one actor: {@code action|actor_type|roles}. */
    private static List<String> rowsOf(String actor) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Connection connection = AuditDatabase.asRuntime();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT action, actor_type, array_to_string(actor_roles, ',') FROM audit.audit_event"
                                + " WHERE stream = 'console' AND actor = ? ORDER BY seq")) {
            statement.setString(1, actor);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    rows.add(result.getString(1) + "|" + result.getString(2) + "|" + result.getString(3));
                }
            }
        }
        return rows;
    }

    @Test
    @DisplayName("an anonymous request is sent to the identity provider's sign-in")
    void anonymousRedirectedToLogin() throws Exception {
        mvc.perform(get(PROBE))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/oauth2/authorization/keycloak"));
    }

    @Test
    @DisplayName("a signed-in user without the auditor role gets 403 refused.html and one SIGN_IN_REFUSED row")
    void consoleRefusesUserWithoutAuditor() throws Exception {
        String subject = newSubject();

        mvc.perform(get(PROBE).with(oidcLogin().idToken(token -> token.subject(subject))
                        .authorities(new SimpleGrantedAuthority("ROLE_OTHER"))))
                .andExpect(status().isForbidden())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("not an auditor")));

        assertThat(rowsOf(subject)).containsExactly("SIGN_IN_REFUSED|AUDITOR|other");
    }

    @Test
    @DisplayName("a refused user's later requests in the same session add no row")
    void refusalIsAuditedOncePerSession() throws Exception {
        String subject = newSubject();
        MockHttpSession session = new MockHttpSession();

        for (int attempt = 0; attempt < 3; attempt++) {
            mvc.perform(get(PROBE).session(session).with(oidcLogin().idToken(token -> token.subject(subject))
                            .authorities(new SimpleGrantedAuthority("ROLE_OTHER"))))
                    .andExpect(status().isForbidden());
        }

        assertThat(rowsOf(subject)).hasSize(1);
    }

    @Test
    @DisplayName("an auditor reaches the console, and nothing is recorded by merely reading a page")
    void auditorReachesConsole() throws Exception {
        String subject = newSubject();

        mvc.perform(get(PROBE).with(oidcLogin().idToken(token -> token.subject(subject)).authorities(AUDITOR)))
                .andExpect(status().isOk())
                .andExpect(content().string("probe"));

        assertThat(rowsOf(subject)).isEmpty();
    }

    @Test
    @DisplayName("the health endpoint answers without a sign-in")
    void healthIsOpen() throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
    }

    @Test
    @DisplayName("a successful sign-in of an auditor is one SIGN_IN row; a user without the role adds none")
    void signInIsAudited() throws Exception {
        String subject = newSubject();
        String refusedSubject = newSubject();

        context.publishEvent(new AuthenticationSuccessEvent(login(subject, AUDITOR)));
        context.publishEvent(new AuthenticationSuccessEvent(login(refusedSubject,
                new SimpleGrantedAuthority("ROLE_OTHER"))));

        assertThat(rowsOf(subject)).containsExactly("SIGN_IN|AUDITOR|auditor");
        assertThat(rowsOf(refusedSubject)).isEmpty();
    }

    private static OAuth2AuthenticationToken login(String subject, GrantedAuthority role) {
        OidcIdToken idToken = OidcIdToken.withTokenValue("token").subject(subject).build();
        return new OAuth2AuthenticationToken(new DefaultOidcUser(List.of(role), idToken), List.of(role), "keycloak");
    }

    @Test
    @DisplayName("a POST without a CSRF token is refused, and is not taken for a refused sign-in")
    void postWithoutCsrfRefused() throws Exception {
        String subject = newSubject();

        mvc.perform(post(PROBE).with(oidcLogin().idToken(token -> token.subject(subject)).authorities(AUDITOR)))
                .andExpect(status().isForbidden());
        mvc.perform(post(PROBE).with(csrf())
                        .with(oidcLogin().idToken(token -> token.subject(subject)).authorities(AUDITOR)))
                .andExpect(status().isOk());

        assertThat(rowsOf(subject)).isEmpty();
    }

    @Test
    @DisplayName("every response denies framing and sniffing and carries the strict content security policy")
    void securityHeadersSet() throws Exception {
        mvc.perform(get(PROBE).with(oidcLogin().authorities(AUDITOR)))
                .andExpect(header().string("X-Frame-Options", "DENY"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Content-Security-Policy", CSP))
                .andExpect(header().string("Referrer-Policy", "no-referrer"));
    }

    /** The Set-Cookie header of a real request to the sign-in start, which opens the session. */
    private static String sessionCookie(ConfigurableApplicationContext running) throws Exception {
        String port = running.getEnvironment().getProperty("local.server.port");
        HttpResponse<Void> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/oauth2/authorization/keycloak")).build(),
                HttpResponse.BodyHandlers.discarding());
        assertThat(response.statusCode()).isEqualTo(302);
        return response.headers().allValues("Set-Cookie").stream()
                .filter(cookie -> cookie.startsWith("JSESSIONID="))
                .findFirst().orElseThrow();
    }

    @Test
    @DisplayName("the session cookie a real request gets is HttpOnly, Secure and SameSite=Lax")
    void sessionCookieFlags() throws Exception {
        assertThat(sessionCookie(context)).contains("HttpOnly", "Secure", "SameSite=Lax");
    }

    @Test
    @DisplayName("Secure follows AUDIT_COOKIE_SECURE; HttpOnly and SameSite=Lax stay")
    void sessionCookieSecureFollowsSetting() throws Exception {
        try (ConfigurableApplicationContext plain = start(true, "false")) {
            assertThat(sessionCookie(plain)).contains("HttpOnly", "SameSite=Lax").doesNotContain("Secure");
        }
    }

    @Test
    @DisplayName("the idle timeout is the setting")
    void sessionIdleTimeout() {
        assertThat(context.getEnvironment().getProperty("server.servlet.session.timeout")).isEqualTo("30m");
    }

    @Test
    @DisplayName("a session ends session-max after its sign-in however busy it is: the next request is sent to sign in"
            + " again, and the session is gone")
    void sessionEndsAtItsMaximum() throws Exception {
        try (ConfigurableApplicationContext brief = start(true, "true", "3s")) {
            MockMvc console = MockMvcBuilders.webAppContextSetup((WebApplicationContext) brief)
                    .apply(springSecurity()).build();
            MockHttpSession session = new MockHttpSession();
            String subject = newSubject();

            console.perform(get(PROBE).session(session).with(oidcLogin().idToken(token -> token.subject(subject))
                    .authorities(AUDITOR))).andExpect(status().isOk());
            Thread.sleep(1500);
            console.perform(get(PROBE).session(session).with(oidcLogin().idToken(token -> token.subject(subject))
                    .authorities(AUDITOR))).andExpect(status().isOk());
            Thread.sleep(2000);
            console.perform(get(PROBE).session(session).with(oidcLogin().idToken(token -> token.subject(subject))
                            .authorities(AUDITOR)))
                    .andExpect(status().isFound())
                    .andExpect(redirectedUrl("/oauth2/authorization/keycloak"));

            assertThat(session.isInvalid()).isTrue();
        }
        assertThat(context.getEnvironment().getProperty("elioo.audit.console.session-max")).isEqualTo("8h");
    }

    @Test
    @DisplayName("a different user refused on the same session is a new refusal, with its own row")
    void refusalPerSubject() throws Exception {
        String first = newSubject();
        String second = newSubject();
        MockHttpSession session = new MockHttpSession();

        for (String subject : List.of(first, second, second)) {
            mvc.perform(get(PROBE).session(session).with(oidcLogin().idToken(token -> token.subject(subject))
                            .authorities(new SimpleGrantedAuthority("ROLE_OTHER"))))
                    .andExpect(status().isForbidden());
        }

        assertThat(rowsOf(first)).hasSize(1);
        assertThat(rowsOf(second)).hasSize(1);
    }

    @Test
    @DisplayName("a forked first attempt is retried in a new transaction and stores exactly one row")
    void forkedFirstAttemptStoresOneRow() throws Exception {
        AuditEventStore real = context.getBean(AuditEventStore.class);
        AuditEventStore forkingOnce = mock(AuditEventStore.class);
        when(forkingOnce.append(any(), isNull(), any(), any()))
                .thenThrow(new StreamForkedException("console"))
                .thenAnswer(call -> real.append(call.getArgument(0), call.getArgument(1), call.getArgument(2),
                        call.getArgument(3)));
        ConsoleAuditor auditor = new ConsoleAuditor(forkingOnce, context.getBean(tools.jackson.databind.json.JsonMapper.class),
                context.getBean(java.time.Clock.class), "test");
        String subject = newSubject();

        auditor.record(ConsoleAuditor.Action.SEARCH, subject, List.of("auditor"), null, java.util.Map.of("q", "x"));

        verify(forkingOnce, times(2)).append(any(), isNull(), any(), any());
        assertThat(rowsOf(subject)).containsExactly("SEARCH|AUDITOR|auditor");
    }

    /**
     * The chain's OIDC sign-in uses the console's clients ({@link ConsoleOidcClients}), not Spring Security's own: a
     * dropped {@code tokenEndpoint} or {@code oidcUserService}, or a second decoder-factory bean that makes Spring fall
     * back to its own, would leave the sign-in's calls unbounded and every other test green.
     */
    @Test
    @DisplayName("the sign-in's token, key-set and userinfo clients are the console's: on the kit's pool, and observed")
    void signInUsesTheConsoleClients() {
        OidcAuthorizationCodeAuthenticationProvider oidc =
                oidcProvider(context.getBean("consoleChain", SecurityFilterChain.class));
        ClientHttpRequestFactory pool = context.getBean(ClientHttpRequestFactory.class);
        ObservationRegistry observations = context.getBean(ObservationRegistry.class);
        Object tokenClient = context.getBean("consoleTokenResponseClient");
        DefaultOAuth2UserService userInfo = context.getBean("consoleUserInfoService", DefaultOAuth2UserService.class);

        assertThat(ReflectionTestUtils.getField(oidc, "accessTokenResponseClient")).isSameAs(tokenClient);
        assertThat(ReflectionTestUtils.getField(oidc, "jwtDecoderFactory"))
                .isSameAs(context.getBean("consoleIdTokenDecoders"))
                .isSameAs(context.getBean(JwtDecoderFactory.class));
        Object signInCheck = ReflectionTestUtils.getField(oidc, "userService");
        assertThat(signInCheck).isInstanceOf(TenantSignInCheck.class);
        Object oidcUsers = ReflectionTestUtils.getField(signInCheck, "delegate");
        assertThat(oidcUsers).isInstanceOf(OidcUserService.class);
        assertThat(ReflectionTestUtils.getField(oidcUsers, "oauth2UserService")).isSameAs(userInfo);

        Object tokenCalls = ReflectionTestUtils.getField(tokenClient, "restClient");
        assertThat(ReflectionTestUtils.getField(tokenCalls, "clientRequestFactory")).isSameAs(pool);
        assertThat(ReflectionTestUtils.getField(tokenCalls, "observationRegistry")).isSameAs(observations);
        Object userInfoCalls = ReflectionTestUtils.getField(userInfo, "restOperations");
        assertThat(userInfoCalls).isInstanceOf(RestTemplate.class);
        assertThat(((RestTemplate) userInfoCalls).getRequestFactory()).isSameAs(pool);
        assertThat(((RestTemplate) userInfoCalls).getObservationRegistry()).isSameAs(observations);
    }

    /** The OIDC provider of the chain's sign-in filter, under the authentication observation if there is one. */
    private static OidcAuthorizationCodeAuthenticationProvider oidcProvider(SecurityFilterChain chain) {
        OAuth2LoginAuthenticationFilter login = chain.getFilters().stream()
                .filter(OAuth2LoginAuthenticationFilter.class::isInstance)
                .map(OAuth2LoginAuthenticationFilter.class::cast)
                .findFirst()
                .orElseThrow();
        Object manager = ReflectionTestUtils.getField(login, "authenticationManager");
        while (!(manager instanceof ProviderManager)) {
            manager = ReflectionTestUtils.getField(manager, "delegate");
        }
        return ((ProviderManager) manager).getProviders().stream()
                .filter(OidcAuthorizationCodeAuthenticationProvider.class::isInstance)
                .map(OidcAuthorizationCodeAuthenticationProvider.class::cast)
                .findFirst()
                .orElseThrow();
    }

    @Test
    @DisplayName("the console off: no sign-in, every path but the health endpoint is 404")
    void consoleDisabledAnswers404() throws Exception {
        try (ConfigurableApplicationContext off = start(false)) {
            MockMvc disabled = MockMvcBuilders.webAppContextSetup((WebApplicationContext) off)
                    .apply(springSecurity()).build();

            disabled.perform(get(PROBE)).andExpect(status().isNotFound());
            disabled.perform(get("/")).andExpect(status().isNotFound());
            disabled.perform(get("/oauth2/authorization/keycloak")).andExpect(status().isNotFound());
            disabled.perform(post(PROBE)).andExpect(status().isNotFound());
            disabled.perform(get("/actuator/health")).andExpect(status().isOk());
        }
    }
}
