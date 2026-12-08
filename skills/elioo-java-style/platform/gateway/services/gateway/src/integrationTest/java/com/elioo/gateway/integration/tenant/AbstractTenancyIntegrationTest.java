package com.elioo.gateway.integration.tenant;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.reactive.server.WebTestClient;

import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;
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
