package com.elioo.gateway.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class TenancyPropertiesTest {

    private static final String GROUP = "elioo.gateway.tenancy.groups[0].";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(TenancyStartupCheck.class);

    private static String[] on(String... more) {
        String[] base = {"elioo.tenancy.enabled=true", "elioo.gateway.tenancy.bootstrap-servers=kafka:9092",
            GROUP + "name=staff", GROUP + "mode=realm", GROUP + "paths[0]=/api/**"};
        String[] all = new String[base.length + more.length];
        System.arraycopy(base, 0, all, 0, base.length);
        System.arraycopy(more, 0, all, base.length, more.length);
        return all;
    }

    @Test
    void groupsWithTenancyOffRefuseToStart() {
        runner.withPropertyValues(GROUP + "name=staff", GROUP + "mode=realm", GROUP + "paths[0]=/api/**")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(rootMessage(context.getStartupFailure()))
                            .contains("elioo.gateway.tenancy.groups configured but elioo.tenancy.enabled is false");
                });
    }

    @Test
    void tenancyWithoutGroupsRefusesToStart() {
        runner.withPropertyValues("elioo.tenancy.enabled=true", "elioo.gateway.tenancy.bootstrap-servers=kafka:9092")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(rootMessage(context.getStartupFailure()))
                            .contains("elioo.gateway.tenancy.groups is empty");
                });
    }

    @Test
    void firebaseWithTenancyRefusesToStart() {
        runner.withPropertyValues(on("elioo.gateway.auth.provider=firebase")).run(context -> {
            assertThat(context).hasFailed();
            assertThat(rootMessage(context.getStartupFailure())).contains("tenancy needs the keycloak provider");
        });
    }

    @Test
    void tenancyWithoutBootstrapServersRefusesToStartUnlessTheFeedIsOff() {
        String[] noBootstrap = {"elioo.tenancy.enabled=true", GROUP + "name=staff", GROUP + "mode=realm",
            GROUP + "paths[0]=/api/**"};
        runner.withPropertyValues(noBootstrap).run(context -> {
            assertThat(context).hasFailed();
            assertThat(rootMessage(context.getStartupFailure())).contains("elioo.gateway.tenancy.bootstrap-servers");
        });
        runner.withPropertyValues(noBootstrap).withPropertyValues("elioo.gateway.tenancy.feed-enabled=false")
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void tenancyOffNeedsNothing() {
        runner.run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void tenancyOnWithGroupsAndBootstrapStarts() {
        runner.withPropertyValues(on()).run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void groupsBindWithWireModesAndDefaults() {
        new ApplicationContextRunner().withUserConfiguration(Props.class)
                .withPropertyValues(
                        "elioo.gateway.tenancy.groups[0].name=staff",
                        "elioo.gateway.tenancy.groups[0].mode=realm",
                        "elioo.gateway.tenancy.groups[0].tenant-hosts=true",
                        "elioo.gateway.tenancy.groups[0].paths[0]=/api/**",
                        "elioo.gateway.tenancy.groups[1].name=members",
                        "elioo.gateway.tenancy.groups[1].mode=organization",
                        "elioo.gateway.tenancy.groups[1].hosts[0]=app.it.example",
                        "elioo.gateway.tenancy.groups[1].paths[0]=/api/**",
                        "elioo.gateway.tenancy.groups[2].name=partner",
                        "elioo.gateway.tenancy.groups[2].mode=api-client",
                        "elioo.gateway.tenancy.groups[2].hosts[0]=api.it.example",
                        "elioo.gateway.tenancy.groups[2].paths[0]=/api/*/appointment/doctor/**")
                .run(context -> {
                    TenancyProperties properties = context.getBean(TenancyProperties.class);
                    assertThat(properties.groups()).extracting(RouteGroup::mode)
                            .containsExactly(TenantMode.REALM, TenantMode.ORGANIZATION, TenantMode.API_CLIENT);
                    assertThat(properties.groups().get(0).tenantHosts()).isTrue();
                    assertThat(properties.groups().get(1).hosts()).containsExactly("app.it.example");
                    assertThat(properties.topic()).isEqualTo("platform.tenant.v1");
                    assertThat(properties.feedEnabled()).isTrue();
                    assertThat(properties.signIn().tenantCodePage()).isFalse();
                    assertThat(properties.kafka()).isEmpty();
                });
    }

    @Test
    void aGroupWithoutPathsIsRefused() {
        new ApplicationContextRunner().withUserConfiguration(Props.class)
                .withPropertyValues(GROUP + "name=staff", GROUP + "mode=realm")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void feedSettingsAreTheFixedOnesAndExtrasCannotChangeThem() {
        TenancyProperties properties = new TenancyProperties("platform.tenant.v1", "kafka:9092",
                Map.of("group.id", "x", "enable.auto.commit", "true", "security.protocol", "SASL_SSL"), true,
                java.util.List.of(), new TenancyProperties.SignIn(false));

        Map<String, Object> settings = TenantFeed.settings(properties);

        assertThat(settings).containsEntry("bootstrap.servers", "kafka:9092")
                .containsEntry("client.id", "gateway-tenant-feed").containsEntry("enable.auto.commit", "false")
                .containsEntry("auto.offset.reset", "earliest").containsEntry("isolation.level", "read_committed")
                .containsEntry("security.protocol", "SASL_SSL").doesNotContainKey("group.id");
    }

    private static String rootMessage(Throwable failure) {
        Throwable t = failure;
        while (t.getCause() != null) {
            t = t.getCause();
        }
        return t.getMessage();
    }

    @Configuration
    @EnableConfigurationProperties(TenancyProperties.class)
    static class Props {
    }
}
