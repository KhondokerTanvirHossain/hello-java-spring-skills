package com.elioo.flags.integration;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;

import org.ff4j.core.Feature;
import org.ff4j.springjdbc.store.FeatureStoreSpringJdbc;
import org.ff4j.springjdbc.store.PropertyStoreSpringJdbc;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import tools.jackson.databind.json.JsonMapper;

/**
 * Base for the per-tenant override tests (T§5.7): a server with one tenant token. Every test works
 * under its own slug and route flags, named from {@link #tag}, and {@link #cleanUpTenantRows} removes
 * what they wrote, audit rows included.
 */
abstract class AbstractTenantTest extends AbstractFlagsServerTest {

    /** The tenant token (40 characters). */
    protected static final String TENANT_TOKEN = "tenant-token-dddddddddddddddddddddddddd";

    /** Lower-case hex, so it is a valid slug part. */
    protected final String tag = UUID.randomUUID().toString().substring(0, 8);
    protected final String slug = "t9-" + tag;
    protected final HttpClient http = HttpClient.newHttpClient();

    @Autowired
    protected JsonMapper json;
    @Autowired
    protected FeatureStoreSpringJdbc rawFeatures;
    @Autowired
    protected PropertyStoreSpringJdbc rawProperties;

    @DynamicPropertySource
    static void tenantToken(DynamicPropertyRegistry registry) {
        registry.add("elioo.flags-server.tenant-tokens", () -> TENANT_TOKEN);
    }

    @AfterEach
    void cleanUpTenantRows() {
        ownerJdbc().sql("DELETE FROM flags.flag_registration WHERE uid LIKE :p").param("p", "%" + tag + "%").update();
        ownerJdbc().sql("DELETE FROM flags.ff4j_features WHERE feat_uid LIKE :p").param("p", "%" + tag + "%").update();
        ownerJdbc().sql("DELETE FROM flags.ff4j_properties WHERE property_id LIKE :p")
                .param("p", "%" + tag + "%").update();
        ownerJdbc().sql("DELETE FROM flags.audit_event WHERE target LIKE :p").param("p", "%" + tag + "%").update();
    }

    /** A route flag of this test, created on in the store. */
    protected String route(String name) {
        String uid = "route.GET./" + tag + "/" + name;
        rawFeatures.create(new Feature(uid, true, "d", "svc-" + tag));
        return uid;
    }

    protected HttpResponse<String> send(String method, String path, String token, String body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl() + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        try {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException failure) {
            throw new IllegalStateException(method + " " + path + " failed", failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(method + " " + path + " interrupted", interrupted);
        }
    }

    /** The audit rows of a target, oldest first. */
    protected List<java.util.Map<String, Object>> auditRows(String target) {
        return ownerJdbc().sql("SELECT action, actor, actor_type, target_type FROM flags.audit_event "
                + "WHERE target = :t ORDER BY at, id").param("t", target).query().listOfRows();
    }
}
