package com.elioo.tenants.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

@DisplayName("API security")
class SecurityIntegrationTest extends ApiTestBase {

    @Test
    @DisplayName("no token is 401 AUTH_REQUIRED, in the envelope")
    void noTokenIs401AuthRequired() throws Exception {
        mvc.perform(get("/api/tenants")).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error.code").value("AUTH_REQUIRED"));
        mvc.perform(post("/api/tenants").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("a token without platform-admin is 403 AUTH_FORBIDDEN, on every API path")
    void tokenWithoutPlatformAdminIs403() throws Exception {
        for (String path : new String[] {"/api/tenants", "/api/tenants/acme", "/api/anything"}) {
            mvc.perform(get(path).with(token("mallory", "auditor", "platform-auditor"))).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("AUTH_FORBIDDEN"));
        }
        mvc.perform(post("/api/tenants/republish").with(token("mallory"))).andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("a platform admin passes")
    void platformAdminPasses() throws Exception {
        mvc.perform(get("/api/tenants").with(admin("alice"))).andExpect(status().isOk());
    }

    @Test
    @DisplayName("the health endpoint is open")
    void healthIsOpen() throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    @DisplayName("only /actuator/health is exposed: every other actuator path is 404, for anyone")
    void onlyHealthIsExposed() throws Exception {
        for (String path : new String[] {"/actuator/env", "/actuator/info", "/actuator/metrics", "/actuator/beans"}) {
            mvc.perform(get(path)).andExpect(status().isNotFound());
            mvc.perform(get(path).with(admin("alice"))).andExpect(status().isNotFound());
        }
    }

    @Test
    @DisplayName("any other path outside /api is refused: 401 without a token")
    void everythingElseIsDenied() throws Exception {
        mvc.perform(get("/")).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error.code").value("AUTH_REQUIRED"));
        mvc.perform(post("/anything")).andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("a bearer token while the issuer cannot be reached is 503, not 500")
    void unreachableIssuerIs503() throws Exception {
        mvc.perform(get("/api/tenants").header("Authorization", "Bearer abc.def.ghi"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("DOWNSTREAM_UNAVAILABLE"));
    }
}
