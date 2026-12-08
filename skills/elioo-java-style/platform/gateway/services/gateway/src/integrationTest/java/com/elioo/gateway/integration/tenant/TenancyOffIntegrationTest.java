package com.elioo.gateway.integration.tenant;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

import com.elioo.gateway.integration.AbstractGatewayIntegrationTest;
import com.elioo.gateway.tenant.TenantDirectory;
import com.elioo.gateway.tenant.TenantFeed;

/** The plain {@code it} profile: tenancy is off, and the gateway is today's. */
@TestPropertySource(properties = {
    "management.endpoint.health.show-components=always",
    "management.endpoint.health.show-details=always"
})
class TenancyOffIntegrationTest extends AbstractGatewayIntegrationTest {

    @Autowired
    private ApplicationContext context;
    @Autowired
    private Environment environment;

    @BeforeEach
    void reset() {
        resetServers();
        appointment.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withBody("ok")));
    }

    @Test
    void noTenancyBeans() {
        assertThat(context.getBeanNamesForType(TenantDirectory.class)).isEmpty();
        assertThat(context.getBeanNamesForType(TenantFeed.class)).isEmpty();
        assertThat(Arrays.stream(context.getBeanDefinitionNames()))
                .noneMatch(name -> name.equalsIgnoreCase("tenantGate") || name.equals("tenantRegistry"));
    }

    @Test
    void readinessIsTodays() {
        WebTestClient.bindToServer()
                .baseUrl("http://127.0.0.1:" + environment.getProperty("local.management.port")).build()
                .get().uri("/actuator/health/readiness").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.status").isEqualTo("UP")
                .jsonPath("$.components.readinessState.status").isEqualTo("UP")
                .jsonPath("$.components.length()").isEqualTo(1);
    }

    @Test
    void xTenantHeaderPassesAsToday() {
        client.get().uri("/api/v2/appointment/public/x").header("X-Tenant", "acme").exchange()
                .expectStatus().isOk();

        appointment.verify(getRequestedFor(anyUrl()).withHeader("X-Tenant", equalTo("acme")));
    }
}
