package com.elioo.tenants.flags;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.delete;
import static com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.config.RegistryProperties.Flags;
import com.elioo.tenants.lifecycle.Process;
import com.elioo.tenants.lifecycle.StepFailedException;
import com.elioo.tenants.lifecycle.StepResult;
import com.elioo.tenants.lifecycle.StepRun;
import com.elioo.tenants.support.DownPort;
import com.elioo.tenants.tenant.Tenant;
import com.elioo.tenants.tenant.TenantFixtures;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;

/** The flags steps against a stand-in for the flags server's tenant API. */
@DisplayName("Flags steps")
class FlagsStepsIntegrationTest {

    private static final String TOKEN = "flags-token-0123456789";

    private static WireMockServer server;

    private final Tenant tenant = TenantFixtures.tenant(TenantFixtures.slug());

    @BeforeAll
    static void start() {
        server = new WireMockServer(WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort());
        server.start();
    }

    @AfterAll
    static void stop() {
        server.stop();
    }

    @BeforeEach
    void reset() {
        server.resetAll();
    }

    private static RegistryProperties settings(Flags flags) {
        RegistryProperties base = TenantFixtures.settings();
        return new RegistryProperties(base.databases(), base.contexts(), base.baseDomain(), base.keycloak(), flags, base.audit(),
                base.defaultRequestsPerSecond(), base.migrationTimeout(), base.exportTimeout(), base.stepPoll());
    }

    private static RegistryProperties on(Map<String, Boolean> defaults) {
        return settings(new Flags("http://localhost:" + server.port(), TOKEN, defaults));
    }

    private static StepRun run(Process process, String step) {
        return new StepRun(process, step, 1, TenantFixtures.now(), null);
    }

    private SeedFlagsStep seed(RegistryProperties settings) {
        return new SeedFlagsStep(new FlagsClient(settings.flags()), settings);
    }

    private DeleteFlagsStep remove(RegistryProperties settings) {
        return new DeleteFlagsStep(new FlagsClient(settings.flags()));
    }

    @Test
    @DisplayName("seed sends the configured defaults with the bearer token")
    void seedSendsTheConfiguredDefaults() {
        server.stubFor(put(urlEqualTo("/flags/tenants/" + tenant.id() + "/overrides"))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody("{\"set\":1,\"unchanged\":0}")));

        StepResult result = seed(on(Map.of("route.reports", false))).run(tenant, run(Process.PROVISION, "seed-flags"));

        assertThat(result).isInstanceOf(StepResult.Done.class);
        server.verify(putRequestedFor(urlEqualTo("/flags/tenants/" + tenant.id() + "/overrides"))
                .withHeader("Authorization", equalTo("Bearer " + TOKEN))
                .withRequestBody(equalToJson("{\"overrides\":{\"route.reports\":false}}")));
    }

    @Test
    @DisplayName("seed is skipped when the flags server is off or no defaults are set")
    void seedSkippedWhenFlagsOff() {
        StepResult off = seed(settings(new Flags("", TOKEN, Map.of("route.reports", false)))).run(tenant, run(Process.PROVISION, "seed-flags"));
        StepResult none = seed(on(Map.of())).run(tenant, run(Process.PROVISION, "seed-flags"));

        assertThat(off).isEqualTo(new StepResult.Skipped("flags off"));
        assertThat(none).isEqualTo(new StepResult.Skipped("no default flags"));
        assertThat(server.getAllServeEvents()).isEmpty();
    }

    @Test
    @DisplayName("a 400 fails with the status only, never the token")
    void seedFailsOn400WithStatusOnly() {
        server.stubFor(put(urlEqualTo("/flags/tenants/" + tenant.id() + "/overrides"))
                .willReturn(aResponse().withStatus(400).withBody("{\"code\":\"FIELD_INVALID\",\"detail\":\"" + TOKEN + "\"}")));

        assertThatThrownBy(() -> seed(on(Map.of("route.reports", false))).run(tenant, run(Process.PROVISION, "seed-flags")))
                .isInstanceOf(StepFailedException.class)
                .hasMessage("flags server answered 400")
                .satisfies(failure -> assertThat(failure.toString()).doesNotContain(TOKEN));
    }

    @Test
    @DisplayName("an unreachable flags server fails without the URL or the token")
    void unreachableFailsWithoutSecrets() {
        RegistryProperties down = settings(new Flags("http://user:pw@127.0.0.1:" + DownPort.PORT, TOKEN, Map.of("route.reports", false)));

        assertThatThrownBy(() -> seed(down).run(tenant, run(Process.PROVISION, "seed-flags")))
                .isInstanceOf(StepFailedException.class)
                .satisfies(failure -> assertThat(failure.toString()).doesNotContain(TOKEN).doesNotContain("pw@").doesNotContain("127.0.0.1"));
    }

    @Test
    @DisplayName("delete removes every override and reports the count")
    void deleteRemovesAll() {
        server.stubFor(delete(urlEqualTo("/flags/tenants/" + tenant.id()))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody("{\"removed\":3}")));

        StepResult result = remove(on(Map.of())).run(tenant, run(Process.OFFBOARD, "delete-flags"));

        assertThat(result).isInstanceOf(StepResult.Done.class);
        assertThat(((StepResult.Done) result).detail().get("removed").asInt()).isEqualTo(3);
        server.verify(deleteRequestedFor(urlEqualTo("/flags/tenants/" + tenant.id())).withHeader("Authorization", equalTo("Bearer " + TOKEN)));
    }

    @Test
    @DisplayName("delete is skipped when the flags server is off")
    void deleteSkippedWhenFlagsOff() {
        StepResult result = remove(settings(new Flags(null, TOKEN, Map.of()))).run(tenant, run(Process.OFFBOARD, "delete-flags"));

        assertThat(result).isInstanceOf(StepResult.Skipped.class);
        assertThat(server.getAllServeEvents()).isEmpty();
    }
}
