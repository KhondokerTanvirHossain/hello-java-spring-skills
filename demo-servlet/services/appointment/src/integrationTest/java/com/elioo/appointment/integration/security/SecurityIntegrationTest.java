package com.elioo.appointment.integration.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;

import com.elioo.appointment.core.filters.HeaderNames;
import com.elioo.appointment.integration.AbstractIntegrationTest;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The default mode, standard (GUIDE §6, decided: D4): every API call carries a verified JWT;
 * health needs none. Failures answer 401 in the envelope.
 */
@DisplayName("Security, standard mode")
@Import(WhoAmIRoute.class)
class SecurityIntegrationTest extends AbstractIntegrationTest {

    private static final JsonMapper JSON = new JsonMapper();

    @Value("${spring.application.name}")
    private String appName;

    @LocalServerPort
    private int port;

    @Test
    @DisplayName("no token is 401 AUTH_REQUIRED in the envelope")
    void noTokenIs401() {
        restTestClient.get().uri(WhoAmIRoute.PATH)
                .exchange()
                .expectStatus().isUnauthorized()
                .expectBody()
                .jsonPath("$.success").isEqualTo(false)
                .jsonPath("$.error.code").isEqualTo("AUTH_REQUIRED");
    }

    @Test
    @DisplayName("an expired token is 401")
    void expiredTokenIs401() {
        restTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.expired("user-a")))
                .exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("a token signed by another key is 401")
    void otherKeyIs401() {
        restTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.signedByOtherKey("user-a")))
                .exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("a forged identity header without a token is still 401")
    void identityHeaderAloneIs401() {
        restTestClient.get().uri(WhoAmIRoute.PATH)
                .header("x-identity", "user-a")
                .exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    @DisplayName("a valid token reaches the endpoint as its subject, with its roles")
    void validTokenReachesTheEndpoint() {
        restTestClient.get().uri(WhoAmIRoute.DOCTOR_PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a", "KIT-B")))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.userId").isEqualTo("user-a")
                .jsonPath("$.roles[0]").isEqualTo("KIT-B");
    }

    @Test
    @DisplayName("health needs no token")
    void healthNeedsNoToken() {
        restTestClient.get().uri("/actuator/health")
                .exchange()
                .expectStatus().isOk();
    }

    @Test
    @DisplayName("a signed token without a subject is 401, not 500")
    void tokenWithoutSubjectIs401() {
        restTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.withoutSubject()))
                .exchange()
                .expectStatus().isUnauthorized()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("AUTH_REQUIRED");
    }

    @Test
    @DisplayName("a token for one role on another role's route is 403 AUTH_FORBIDDEN in the envelope (accepted: P20)")
    void anotherRolesRouteIs403() {
        restTestClient.get().uri(WhoAmIRoute.DOCTOR_PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a", "KIT-A")))
                .exchange()
                .expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.success").isEqualTo(false)
                .jsonPath("$.error.code").isEqualTo("AUTH_FORBIDDEN");
    }

    @Test
    @DisplayName("a token with no role is 403 on a role route")
    void noRoleIs403() {
        restTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a")))
                .exchange()
                .expectStatus().isForbidden();
    }

    @Test
    @DisplayName("a path whose role segment is no configured role is 403, even with a valid token (deny by default)")
    void unknownRoleSegmentIs403() {
        restTestClient.get().uri("/api/v1/test/nurse/whoami")
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a", "KIT-A", "KIT-B")))
                .exchange()
                .expectStatus().isForbidden();
    }

    @Test
    @DisplayName("a public route needs no token")
    void publicRouteNeedsNoToken() {
        restTestClient.get().uri(WhoAmIRoute.PUBLIC_PATH)
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class).isEqualTo("pong");
    }

    /**
     * Servlet only: Spring Security's firewall refuses a path that is not normalised before any
     * chain runs. Its default handler sends an error the servlet container forwards to /error, which
     * the chain denies: 401 instead of the reactive stack's 400.
     */
    private void firewallRejects(URI uri, String marker) throws Exception {
        String traceId = "t-firewall-" + marker + "-" + UUID.randomUUID().toString().substring(0, 8);
        restTestClient.get().uri(uri)
                .header(HeaderNames.TRACE_ID, traceId)
                .exchange()
                .expectStatus().isBadRequest()
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                .expectBody()
                .jsonPath("$.success").isEqualTo(false)
                .jsonPath("$.error.code").isEqualTo("HTTP_400");

        List<JsonNode> lines = Files.readAllLines(Path.of(System.getProperty("LOG_DIR"), appName, "app-json.log")).stream()
                .map(JSON::readTree)
                .filter(line -> traceId.equals(line.path("Trace-Id").asString()))
                .toList();
        assertThat(lines).as("the firewall's own line").anySatisfy(line ->
                assertThat(line.path("message").asString()).startsWith("Request rejected by the firewall"));
        assertThat(lines).filteredOn(line -> line.path("message").asString().startsWith("Request rejected"))
                .allSatisfy(line -> assertThat(line.path("message").asString()).doesNotContain("/api/"));
    }

    @Test
    @DisplayName("a path the firewall rejects (a ';' parameter) is 400 HTTP_400 in the envelope, as on the reactive stack, and its line logs no path")
    void semicolonPathIs400() throws Exception {
        firewallRejects(URI.create(WhoAmIRoute.PUBLIC_PATH + ";x=1"), "semicolon");
    }

    @Test
    @DisplayName("a path the firewall rejects (a double slash) is 400 HTTP_400 in the envelope")
    void doubleSlashPathIs400() throws Exception {
        // Absolute: a URI template would merge the two slashes before the request leaves.
        firewallRejects(URI.create("http://localhost:" + port + "/api/v1/test//public/ping"), "double-slash");
    }
}
