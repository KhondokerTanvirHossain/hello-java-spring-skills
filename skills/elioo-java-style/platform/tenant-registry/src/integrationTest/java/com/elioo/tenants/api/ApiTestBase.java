package com.elioo.tenants.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import com.elioo.tenants.TenantRegistryApplication;
import com.elioo.tenants.console.RealmRolesMapper;
import com.elioo.tenants.identity.KeycloakAdmin;
import com.elioo.tenants.identity.OverlayResult;
import com.elioo.tenants.identity.OverlayRunner;
import com.elioo.tenants.support.DownPort;
import com.elioo.tenants.support.RegistryDatabase;

import tools.jackson.databind.json.JsonMapper;

/**
 * The whole application against the registry's Postgres, called through MockMvc with the real security chains. One
 * context for every subclass (the same annotations and properties). The step engine is told to look only every hour
 * and no Kafka is wired, so a step never moves under a test and nothing leaves the outbox: the tests read the rows.
 */
@SpringBootTest(classes = TenantRegistryApplication.class)
@TestPropertySource(locations = "classpath:registry-service.properties")
public abstract class ApiTestBase {

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("REGISTRY_DB_URL", RegistryDatabase.POSTGRES::getJdbcUrl);
        registry.add("REGISTRY_DB_USER", () -> RegistryDatabase.RUNTIME);
        registry.add("REGISTRY_DB_PASSWORD", () -> RegistryDatabase.RUNTIME_PASSWORD);
        registry.add("REGISTRY_JWT_ISSUER_URI", () -> DownPort.url() + "/realms/platform");
    }

    @Autowired
    private WebApplicationContext context;
    @Autowired
    protected JsonMapper mapper;
    @Autowired
    protected JdbcClient jdbc;

    /** No overlay runs under these tests (no Keycloak): a change of hosts reaches the real sync, which gets this one. */
    @MockitoBean
    protected OverlayRunner overlay;
    /** No Keycloak either: the sync's clean-up of a removed host's URIs, and the console's calls, reach this one. */
    @MockitoBean
    protected KeycloakAdmin keycloak;

    protected MockMvc mvc;

    @BeforeEach
    protected void buildMvc() {
        when(overlay.run(any())).thenReturn(new OverlayResult(0, List.of()));
        when(overlay.systemValue("GATEWAY_CLIENT_ID")).thenReturn("health-gateway");
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    /** A platform admin's token, as the identity provider would give it. */
    protected static RequestPostProcessor admin(String username) {
        return token(username, "platform-admin");
    }

    /** A token with these realm roles and a {@code preferred_username}. */
    protected static RequestPostProcessor token(String username, String... roles) {
        return build(Jwt.withTokenValue("test-token").subject("sub-" + username).claim("preferred_username", username), roles);
    }

    /** A platform admin's token with no {@code preferred_username}: the caller is known by its subject only. */
    protected static RequestPostProcessor adminWithSubjectOnly(String subject) {
        return build(Jwt.withTokenValue("test-token").subject(subject), "platform-admin");
    }

    private static RequestPostProcessor build(Jwt.Builder builder, String... roles) {
        Jwt jwt = builder.header("alg", "none").issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(600))
                .claim("realm_access", Map.of("roles", List.of(roles))).build();
        return SecurityMockMvcRequestPostProcessors.jwt().jwt(jwt).authorities(new RealmRolesMapper().convert(jwt));
    }
}
