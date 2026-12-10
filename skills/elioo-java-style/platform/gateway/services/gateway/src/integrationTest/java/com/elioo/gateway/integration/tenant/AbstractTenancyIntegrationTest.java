package com.elioo.gateway.integration.tenant;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.reactive.server.WebTestClient;

import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;
import com.elioo.gateway.support.FakeKeycloak;
import com.elioo.gateway.tenant.TenantDirectory;

import tools.jackson.databind.json.JsonMapper;

/** An integration test with tenancy on and the directory filled by hand (the feed is off, see application-it-tenancy.yml). */
@ActiveProfiles("it-tenancy")
public abstract class AbstractTenancyIntegrationTest extends AbstractGatewayIntegrationTest {

    @Autowired
    protected TenantDirectory directory;
    @Autowired
    protected JsonMapper json;
    @Autowired
    protected Environment environment;

    /** Applies one registry record (its {@code id} is the key) and marks the directory caught up. */
    protected void tenant(String record) {
        directory.apply(json.readTree(record).get("id").asString(), record.getBytes(StandardCharsets.UTF_8));
        directory.markCaughtUp();
    }

    private static final java.util.Map<String, FakeKeycloak> REALMS = new java.util.concurrent.ConcurrentHashMap<>();

    /** The fake Keycloak of one tenant realm (one key per realm for the whole suite). */
    protected static FakeKeycloak realmKeycloak(String realm) {
        return REALMS.computeIfAbsent(realm,
                r -> new FakeKeycloak(keycloak, "https://auth.it.example/realms/" + r, r));
    }

    /**
     * A token of {@code realm} that its introspection calls active: the answer carries {@code active}, {@code sub},
     * the realm's {@code iss} and these claims. Stub again after {@link #resetServers()}.
     */
    protected static String realmToken(String realm, String sub, java.util.Map<String, Object> claims) {
        FakeKeycloak realmKeycloak = realmKeycloak(realm);
        String token = realmKeycloak.signAccessToken(sub);
        realmKeycloak.publishKeys();
        java.util.Map<String, Object> answer = new java.util.LinkedHashMap<>();
        answer.put("active", true);
        answer.put("sub", sub);
        answer.put("iss", "https://auth.it.example/realms/" + realm);
        answer.putAll(claims);
        realmKeycloak.stubIntrospection(token, answer);
        return token;
    }

    /** As {@link #realmToken}, in the configured shared realm. */
    protected static String sharedToken(String sub, java.util.Map<String, Object> claims) {
        String token = fakeKeycloak.signAccessToken(sub);
        fakeKeycloak.publishKeys();
        java.util.Map<String, Object> answer = new java.util.LinkedHashMap<>();
        answer.put("active", true);
        answer.put("sub", sub);
        answer.put("iss", ISSUER);
        answer.putAll(claims);
        fakeKeycloak.stubIntrospection(token, answer);
        return token;
    }

    /** Forgets one tenant, as a tombstone does. */
    protected void forget(String slug) {
        directory.apply(slug, null);
    }

    /** The management port's client, for the probes. */
    protected WebTestClient management() {
        return WebTestClient.bindToServer()
                .baseUrl("http://127.0.0.1:" + environment.getProperty("local.management.port"))
                .responseTimeout(Duration.ofSeconds(10)).build();
    }
}
