package com.elioo.gateway.integration.tenant;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.security.oauth2.client.registration.InMemoryReactiveClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.web.util.UriComponentsBuilder;

import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;
import com.elioo.gateway.support.FakeKeycloak;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;

/**
 * Web sign-in under tenancy (R18, R19, R23): a tenant host signs in to its own realm, the shared host to the shared
 * realm (asking for the organization when some group is in organization mode), sign-in on a tenant that is not
 * active is refused, and the optional tenant-code page leads a user without a subdomain to their realm.
 */
class TenantSignInIntegrationTest extends AbstractTenancyIntegrationTest {

    static final String API = "/api/v1/appointment/patient/me";
    static final String AUTH = "https://auth.it.example/realms/";
    static final String SESSION_KEYS = "spring:session:sessions:";
    static final String FORM = "<form method=\"get\" action=\"/sign-in\"><label for=\"tenant\">Tenant code</label>"
            + "<input id=\"tenant\" name=\"tenant\" required pattern=\"[a-z][a-z0-9-]{1,30}\" autocomplete=\"organization\">"
            + "<button type=\"submit\">Continue</button></form>";
    static final String PAGE = "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\"><title>Sign in</title></head>"
            + "<body>" + FORM + "</body></html>";
    static final String ALERT_PAGE = "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\"><title>Sign in</title>"
            + "</head><body><p role=\"alert\">Unknown tenant code.</p>" + FORM + "</body></html>";

    static final String ACME = record("acme", "realm", "t-acme", "acme.it.example", "active");
    static final String HOSP = record("hosp", "realm", "t-hosp", "hosp.it.example", "active");
    static final String FROZEN = record("frozen", "realm", "t-frozen", "frozen.it.example", "suspended");
    static final String LEAVING = record("leaving", "realm", "t-leaving", "leaving.it.example", "offboarding");
    static final String BUILDING = record("building", "realm", "t-building", "building.it.example", "provisioning");
    static final String RETIRED = record("retired", "realm", "t-retired", "retired.it.example", "removed");

    static String record(String id, String mode, String realm, String host, String status) {
        return """
                {"id":"%s","name":"%s","modes":["%s"],"identity":{"realm":"%s"},"hosts":["%s"],"status":"%s",
                 "plan":"standard","limits":{"requestsPerSecond":50},"updatedAt":"2026-12-08T10:00:00Z"}"""
                .formatted(id, id, mode, realm, host, status);
    }

    /** What one sign-in left: the session cookie and the tokens the realm gave. */
    record SignIn(String session, String accessToken, String refreshToken, String idToken) {}

    @BeforeEach
    void reset() {
        resetServers();
        fakeKeycloak.publishKeys();
        for (String record : List.of(ACME, HOSP, FROZEN, LEAVING, BUILDING, RETIRED)) {
            tenant(record);
        }
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
        healthRecord.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
    }

    static Map<String, String> rawQuery(URI uri) {
        return UriComponentsBuilder.fromUri(uri).build().getQueryParams().toSingleValueMap();
    }

    static String decode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    static ResponseCookie cookie(EntityExchangeResult<?> result, String name) {
        ResponseCookie cookie = result.getResponseCookies().getFirst(name);
        assertThat(cookie).as("Set-Cookie " + name).isNotNull();
        return cookie;
    }

    /** {@code pathAndQuery} sent exactly as written: a String URI would percent-encode its {@code %} again. */
    static URI raw(Environment environment, String pathAndQuery) {
        return URI.create("http://127.0.0.1:" + environment.getProperty("local.server.port") + pathAndQuery);
    }

    /** The start of a sign-in on {@code host}: Keycloak's sign-in page, as the browser is sent there. */
    private URI start(String host) {
        return client.get().uri("/oauth2/authorization/keycloak").header("Host", host).exchange()
                .expectStatus().isFound().expectBody().returnResult().getResponseHeaders().getLocation();
    }

    private static String acmeToken() {
        return realmToken("t-acme", "u1", Map.of("client_id", "web", "tenant_id", "acme", "tenant_mode", "realm"));
    }

    /**
     * Start, the code exchange (the realm answers tokens for "u1", the access token living {@code expiresIn} s) and
     * the callback, all on {@code host}; the session's token is active in {@code realm}.
     */
    private SignIn signIn(String host, String realm, String accessToken, long expiresIn) {
        EntityExchangeResult<byte[]> start = client.get().uri("/oauth2/authorization/keycloak").header("Host", host)
                .exchange().expectStatus().isFound().expectBody().returnResult();
        Map<String, String> raw = rawQuery(start.getResponseHeaders().getLocation());
        String redirect = decode(raw.get("redirect_uri"));
        String callbackPath = URI.create(redirect).getPath();

        FakeKeycloak realmKeycloak = realmKeycloak(realm);
        String refreshToken = "refresh-" + UUID.randomUUID();
        String idToken = realmKeycloak.signIdToken(decode(raw.get("nonce")), "u1");
        realmKeycloak.stubSignIn(accessToken, refreshToken, idToken, "u1", expiresIn);

        EntityExchangeResult<byte[]> callback = client.get()
                .uri(callbackPath + "?code=c&state={state}", decode(raw.get("state"))).header("Host", host)
                .cookie("SESSION", cookie(start, "SESSION").getValue()).exchange()
                .expectStatus().isFound().expectBody().returnResult();
        return new SignIn(cookie(callback, "SESSION").getValue(), accessToken, refreshToken, idToken);
    }

    private static boolean sessionExists(String id) throws Exception {
        return "1".equals(redis.execInContainer("redis-cli", "EXISTS", SESSION_KEYS + id).getStdout().trim());
    }

    @Test
    void tenantHostSignsInToItsRealm() {
        URI location = start("acme.it.example");

        assertThat(location.toString()).startsWith(AUTH + "t-acme/protocol/openid-connect/auth");
        Map<String, String> query = rawQuery(location);
        assertThat(decode(query.get("redirect_uri"))).isEqualTo("https://acme.it.example/login/oauth2/code/tenant-acme");
        assertThat(decode(query.get("scope"))).isEqualTo("openid");
        assertThat(query).containsEntry("code_challenge_method", "S256").containsKey("code_challenge")
                .containsEntry("client_id", FakeKeycloak.GATEWAY_CLIENT_ID);
        assertThat(keycloak.getAllServeEvents()).as("no call to Keycloak at the start").isEmpty();
    }

    @Test
    void otherTenantHostOtherRealm() {
        URI location = start("hosp.it.example");

        assertThat(location.toString()).startsWith(AUTH + "t-hosp/");
        assertThat(decode(rawQuery(location).get("redirect_uri")))
                .isEqualTo("https://hosp.it.example/login/oauth2/code/tenant-hosp");
    }

    @Test
    void sharedHostAsksForOrganization() {
        URI location = start("app.it.example");

        assertThat(location.toString()).startsWith(AUTH + "demo/");
        Map<String, String> query = rawQuery(location);
        assertThat(decode(query.get("scope"))).isEqualTo("openid organization");
        assertThat(decode(query.get("redirect_uri"))).isEqualTo("https://app.it.example/login/oauth2/code/keycloak");
    }

    @Test
    void callbackOnTenantHostCreatesSession() throws Exception {
        String token = acmeToken();
        SignIn signIn = signIn("acme.it.example", "t-acme", token, 300);

        assertThat(sessionExists(signIn.session())).isTrue();
        List<LoggedRequest> exchanges = keycloak.findAll(postRequestedFor(urlEqualTo(realmKeycloak("t-acme").tokenPath())));
        assertThat(exchanges).hasSize(1);
        assertThat(decode(exchanges.get(0).getBodyAsString()))
                .contains("redirect_uri=https://acme.it.example/login/oauth2/code/tenant-acme");

        client.get().uri(API).header("Host", "acme.it.example").cookie("SESSION", signIn.session()).exchange()
                .expectStatus().isOk();

        List<LoggedRequest> relayed = healthRecord.findAll(anyRequestedFor(anyUrl()));
        assertThat(relayed).hasSize(1);
        assertThat(relayed.get(0).getHeader(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer " + token);
    }

    @Test
    void explicitOtherTenantRegistrationIs404() {
        client.get().uri("/oauth2/authorization/tenant-hosp").header("Host", "acme.it.example").exchange()
                .expectStatus().isNotFound().expectHeader().doesNotExist(HttpHeaders.LOCATION);
        client.get().uri("/oauth2/authorization/tenant-hosp").header("Host", "app.it.example").exchange()
                .expectStatus().isNotFound().expectHeader().doesNotExist(HttpHeaders.LOCATION);
        client.get().uri("/oauth2/authorization/made-up").header("Host", "acme.it.example").exchange()
                .expectStatus().isNotFound();
    }

    @Test
    void suspendedTenantSignInIs403() {
        for (String host : List.of("frozen.it.example", "leaving.it.example")) {
            client.get().uri("/oauth2/authorization/keycloak").header("Host", host).exchange()
                    .expectStatus().isForbidden().expectHeader().doesNotExist(HttpHeaders.LOCATION)
                    .expectBody().jsonPath("$.error.code").isEqualTo("TENANT_SUSPENDED");
        }
    }

    @Test
    void provisioningTenantSignInIs503() {
        EntityExchangeResult<byte[]> refused = client.get().uri("/oauth2/authorization/keycloak")
                .header("Host", "building.it.example").exchange()
                .expectStatus().isEqualTo(503)
                .expectBody().jsonPath("$.error.code").isEqualTo("TENANT_NOT_READY").returnResult();

        assertThat(refused.getResponseHeaders().get(HttpHeaders.RETRY_AFTER)).containsExactly("5");
    }

    /** A percent-encoded letter is the same path to Spring's matchers, so it is the same sign-in start here. */
    @Test
    void encodedSignInPathOnSuspendedTenantIs403() {
        client.get().uri(raw(environment, "/oauth2/authoriz%61tion/keycloak")).header("Host", "frozen.it.example")
                .exchange()
                .expectStatus().isForbidden().expectHeader().doesNotExist(HttpHeaders.LOCATION)
                .expectBody().jsonPath("$.error.code").isEqualTo("TENANT_SUSPENDED");
    }

    @Test
    void encodedSignInPathOnUnknownHostIs404() {
        client.get().uri(raw(environment, "/oauth2/authoriz%61tion/keycloak")).header("Host", "unknown.example")
                .exchange()
                .expectStatus().isNotFound().expectHeader().doesNotExist(HttpHeaders.LOCATION);
        client.get().uri(raw(environment, "/oauth2/authorization/%6Beycloak")).header("Host", "unknown.example")
                .exchange()
                .expectStatus().isNotFound().expectHeader().doesNotExist(HttpHeaders.LOCATION);
    }

    /** The callback and logout on a host nobody knows: the same 404 as sign-in start, on the decoded path too. */
    @Test
    void callbackAndLogoutOnUnknownHostAre404() {
        client.get().uri("/login/oauth2/code/keycloak?code=c&state=s").header("Host", "unknown.example").exchange()
                .expectStatus().isNotFound().expectHeader().doesNotExist(HttpHeaders.LOCATION)
                .expectBody().jsonPath("$.error.code").isEqualTo("HTTP_404");
        client.get().uri(raw(environment, "/login/oauth2/c%6Fde/tenant-acme?code=c&state=s"))
                .header("Host", "retired.it.example").exchange()
                .expectStatus().isNotFound().expectHeader().doesNotExist(HttpHeaders.LOCATION);
        client.post().uri("/logout").header("Host", "unknown.example").exchange()
                .expectStatus().isNotFound().expectHeader().doesNotExist(HttpHeaders.LOCATION)
                .expectBody().jsonPath("$.error.code").isEqualTo("HTTP_404");
        client.post().uri(raw(environment, "/log%6Fut")).header("Host", "unknown.example").exchange()
                .expectStatus().isNotFound().expectHeader().doesNotExist(HttpHeaders.LOCATION);
    }

    @Test
    void removedTenantSignInIs404() {
        client.get().uri("/oauth2/authorization/keycloak").header("Host", "retired.it.example").exchange()
                .expectStatus().isNotFound().expectHeader().doesNotExist(HttpHeaders.LOCATION);
    }

    @Test
    void suspendedTenantSessionGets403NotSignOut() throws Exception {
        SignIn signIn = signIn("acme.it.example", "t-acme", acmeToken(), 300);
        tenant(ACME.replace("\"active\"", "\"suspended\""));

        client.get().uri(API).header("Host", "acme.it.example").cookie("SESSION", signIn.session()).exchange()
                .expectStatus().isForbidden()
                .expectBody().jsonPath("$.error.code").isEqualTo("TENANT_SUSPENDED");

        assertThat(sessionExists(signIn.session())).isTrue();
        assertThat(healthRecord.findAll(anyRequestedFor(anyUrl()))).isEmpty();
    }

    /**
     * The tenant is removed while a session rides its realm: the registration is gone, so the session has no token.
     * The access token is due for refresh, which would otherwise ask a registration that no longer exists. The
     * tenant's host is gone too (404), so the session is tried on the shared host.
     */
    @Test
    void removedTenantSessionIs401() {
        SignIn signIn = signIn("acme.it.example", "t-acme", acmeToken(), 30);
        tenant(ACME.replace("\"active\"", "\"removed\""));

        client.get().uri(API).header("Host", "app.it.example").cookie("SESSION", signIn.session()).exchange()
                .expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.error.code").isEqualTo("AUTH_REQUIRED");

        assertThat(keycloak.findAll(postRequestedFor(urlEqualTo(realmKeycloak("t-acme").tokenPath()))
                .withRequestBody(containing("grant_type=refresh_token")))).isEmpty();
        assertThat(healthRecord.findAll(anyRequestedFor(anyUrl()))).isEmpty();
    }

    @Test
    void logoutReturnsToTheTenantHost() throws Exception {
        SignIn signIn = signIn("acme.it.example", "t-acme", acmeToken(), 300);
        String xsrf = cookie(client.get().uri(API).header("Host", "acme.it.example").cookie("SESSION", signIn.session())
                .exchange().expectStatus().isOk().expectBody().returnResult(), "XSRF-TOKEN").getValue();

        EntityExchangeResult<byte[]> logout = client.post().uri("/logout").header("Host", "acme.it.example")
                .cookie("SESSION", signIn.session()).cookie("XSRF-TOKEN", xsrf).header("X-XSRF-TOKEN", xsrf).exchange()
                .expectStatus().isFound().expectBody().returnResult();

        URI location = logout.getResponseHeaders().getLocation();
        assertThat(location.toString()).startsWith(AUTH + "t-acme/protocol/openid-connect/logout?");
        Map<String, String> query = rawQuery(location);
        assertThat(decode(query.get("post_logout_redirect_uri"))).isEqualTo("https://acme.it.example/");
        assertThat(decode(query.get("id_token_hint"))).isEqualTo(signIn.idToken());
        assertThat(sessionExists(signIn.session())).isFalse();
    }

    @Test
    void tenantCodePageOffIs404() {
        client.get().uri("/sign-in").header("Host", "app.it.example").exchange().expectStatus().isNotFound();
        client.get().uri("/sign-in?tenant=acme").header("Host", "app.it.example").exchange().expectStatus().isNotFound();
    }

    /** No group in organization mode: the shared realm is asked for {@code openid} alone. */
    @TestPropertySource(properties = {
        "elioo.gateway.tenancy.groups[0].name=staff",
        "elioo.gateway.tenancy.groups[0].mode=realm",
        "elioo.gateway.tenancy.groups[0].tenant-hosts=true",
        "elioo.gateway.tenancy.groups[0].paths[0]=/api/**",
        "elioo.gateway.tenancy.groups[1].name=partner",
        "elioo.gateway.tenancy.groups[1].mode=api-client",
        "elioo.gateway.tenancy.groups[1].hosts[0]=api.it.example",
        "elioo.gateway.tenancy.groups[1].paths[0]=/api/*/appointment/doctor/**"
    })
    static class WithoutOrganizationGroup extends AbstractTenancyIntegrationTest {

        @BeforeEach
        void reset() {
            resetServers();
        }

        @Test
        void noOrganizationScopeWithoutOrganizationGroup() {
            URI location = client.get().uri("/oauth2/authorization/keycloak").header("Host", "app.it.example")
                    .exchange().expectStatus().isFound().expectBody().returnResult().getResponseHeaders().getLocation();

            assertThat(location.toString()).startsWith(AUTH + "demo/");
            assertThat(decode(rawQuery(location).get("scope"))).isEqualTo("openid");
        }
    }

    /** The tenant-code page on (R19). */
    @TestPropertySource(properties = "elioo.gateway.tenancy.sign-in.tenant-code-page=true")
    static class TenantCodePageOn extends AbstractTenancyIntegrationTest {

        @BeforeEach
        void reset() {
            resetServers();
            for (String record : List.of(ACME, HOSP, FROZEN, LEAVING, BUILDING, RETIRED)) {
                tenant(record);
            }
        }

        private EntityExchangeResult<byte[]> page(String query) {
            return client.get().uri("/sign-in" + query).header("Host", "app.it.example").exchange()
                    .expectStatus().isOk().expectBody().returnResult();
        }

        @Test
        void tenantCodePageServesForm() {
            EntityExchangeResult<byte[]> page = page("");

            assertThat(page.getResponseHeaders().get(HttpHeaders.CONTENT_TYPE)).containsExactly("text/html; charset=utf-8");
            assertThat(page.getResponseHeaders().get(HttpHeaders.CACHE_CONTROL)).containsExactly("no-store");
            assertThat(new String(page.getResponseBodyContent(), StandardCharsets.UTF_8)).isEqualTo(PAGE);
            assertThat(page.getResponseCookies()).doesNotContainKey("SESSION");
        }

        @Test
        void knownCodeRedirects() {
            client.get().uri("/sign-in?tenant=acme").header("Host", "app.it.example").exchange()
                    .expectStatus().isFound()
                    .expectHeader().valueEquals(HttpHeaders.LOCATION, "/oauth2/authorization/tenant-acme");
        }

        @Test
        void unknownAndSuspendedCodesLookAlike() {
            List<String> queries = List.of("?tenant=nobody", "?tenant=frozen", "?tenant=leaving", "?tenant=building",
                    "?tenant=retired", "?tenant=", "?tenant=%3Cscript%3Ealert(1)%3C%2Fscript%3E", "?tenant=ACME");
            for (String query : queries) {
                EntityExchangeResult<byte[]> page = page(query);
                assertThat(new String(page.getResponseBodyContent(), StandardCharsets.UTF_8)).as(query).isEqualTo(ALERT_PAGE);
                assertThat(page.getResponseHeaders().get(HttpHeaders.CONTENT_TYPE)).containsExactly("text/html; charset=utf-8");
                assertThat(page.getResponseHeaders().get(HttpHeaders.CACHE_CONTROL)).containsExactly("no-store");
            }
            // Asked directly, a tenant that is not active looks like one that does not exist.
            for (String slug : List.of("nobody", "frozen", "building", "retired")) {
                client.get().uri("/oauth2/authorization/tenant-" + slug).header("Host", "app.it.example").exchange()
                        .expectStatus().isNotFound().expectHeader().doesNotExist(HttpHeaders.LOCATION);
            }
        }

        @Test
        void explicitRegistrationAllowedOnSharedHostWithPage() {
            URI location = client.get().uri("/oauth2/authorization/tenant-acme").header("Host", "app.it.example")
                    .exchange().expectStatus().isFound().expectBody().returnResult().getResponseHeaders().getLocation();

            assertThat(location.toString()).startsWith(AUTH + "t-acme/protocol/openid-connect/auth");
            assertThat(decode(rawQuery(location).get("redirect_uri")))
                    .isEqualTo("https://app.it.example/login/oauth2/code/tenant-acme");
        }

        @Test
        void encodedExplicitRegistrationOfNonActiveTenantIs404() {
            client.get().uri(raw(environment, "/oauth2/authorization/tenant-%66rozen")).header("Host", "app.it.example")
                    .exchange()
                    .expectStatus().isNotFound().expectHeader().doesNotExist(HttpHeaders.LOCATION);
        }

        @Test
        void encodedTenantCodePageOnUnknownHostIs404() {
            client.get().uri(raw(environment, "/sign-%69n")).header("Host", "unknown.example").exchange()
                    .expectStatus().isNotFound();
        }

        @Test
        void tenantCodePageNotOnTenantHost() {
            client.get().uri("/sign-in").header("Host", "acme.it.example").exchange().expectStatus().isNotFound();
            client.get().uri("/sign-in").header("Host", "unknown.example").exchange().expectStatus().isNotFound();
        }
    }

    /** The plain {@code it} profile: sign-in is today's on any host. */
    static class TenancyOff extends AbstractGatewayIntegrationTest {

        @Autowired
        private ApplicationContext context;

        @BeforeEach
        void reset() {
            resetServers();
        }

        @Test
        void tenancyOffSignInUnchanged() {
            URI location = client.get().uri("/oauth2/authorization/keycloak").header("Host", "acme.it.example")
                    .exchange().expectStatus().isFound().expectBody().returnResult().getResponseHeaders().getLocation();

            assertThat(location.toString()).startsWith(ISSUER + "/protocol/openid-connect/auth?");
            Map<String, String> query = rawQuery(location);
            assertThat(decode(query.get("redirect_uri"))).isEqualTo("https://app.it.example/login/oauth2/code/keycloak");
            assertThat(decode(query.get("scope"))).isEqualTo("openid");
            assertThat(context.getBean(ReactiveClientRegistrationRepository.class))
                    .isInstanceOf(InMemoryReactiveClientRegistrationRepository.class);
            client.get().uri("/sign-in").exchange().expectStatus().isNotFound();
        }
    }
}
