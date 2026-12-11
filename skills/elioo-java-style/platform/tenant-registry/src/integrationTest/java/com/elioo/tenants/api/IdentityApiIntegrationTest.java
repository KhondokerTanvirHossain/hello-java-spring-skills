package com.elioo.tenants.api;

import static com.elioo.tenants.tenant.TenantFixtures.request;
import static com.elioo.tenants.tenant.TenantFixtures.slug;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.elioo.tenants.core.util.exception.AppException;
import com.elioo.tenants.core.validation.ErrorCode;
import com.elioo.tenants.identity.Credentials;
import com.elioo.tenants.tenant.HostsChanged;
import com.elioo.tenants.tenant.Identity;
import com.elioo.tenants.tenant.Tenant;
import com.elioo.tenants.tenant.TenantStore;

/**
 * The credential endpoints and the hand-off of a change of hosts, with the whole application and the identity pieces
 * mocked (their real behaviour is IdentityIntegrationTest's, against Keycloak).
 */
@DisplayName("Identity API")
class IdentityApiIntegrationTest extends ApiTestBase {

    @MockitoBean
    private Credentials credentials;
    @MockitoBean
    private HostsChanged hostsChanged;
    @Autowired
    private TenantStore store;

    private String create() throws Exception {
        String id = slug();
        mvc.perform(post("/api/tenants").with(admin("alice")).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(request(id)))).andExpect(status().isCreated());
        return id;
    }

    private void patchBody(String id, String body) throws Exception {
        mvc.perform(patch("/api/tenants/" + id).with(admin("bob")).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("the credential is returned once, with Cache-Control no-store")
    void credentialIsNotCached() throws Exception {
        String id = create();
        when(credentials.issueApiClientSecret(id, "alice")).thenReturn("the-new-secret");

        mvc.perform(post("/api/tenants/" + id + "/credential").with(admin("alice"))).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.data.clientId").value("api-" + id))
                .andExpect(jsonPath("$.data.clientSecret").value("the-new-secret"));
    }

    @Test
    @DisplayName("the first admin's temporary password is returned once, with Cache-Control no-store")
    void passwordIsNotCached() throws Exception {
        String id = create();
        when(credentials.resetFirstAdminPassword(id, "alice")).thenReturn("a-temporary-password");
        when(credentials.firstAdminUsername(id)).thenReturn("admin");

        mvc.perform(post("/api/tenants/" + id + "/first-admin/password").with(admin("alice"))).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.data.username").value("admin"))
                .andExpect(jsonPath("$.data.temporaryPassword").value("a-temporary-password"));
    }

    @Test
    @DisplayName("a refusal is a 409, and only a platform admin may ask")
    void refusalsAndRoles() throws Exception {
        String id = create();
        when(credentials.issueApiClientSecret(id, "alice")).thenThrow(new AppException(ErrorCode.CONFLICT, "tenant " + id + " has no API client"));

        mvc.perform(post("/api/tenants/" + id + "/credential").with(admin("alice"))).andExpect(status().isConflict())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.not(containsString("public"))));
        mvc.perform(post("/api/tenants/" + id + "/credential").with(token("carol", "auditor"))).andExpect(status().isForbidden());
        mvc.perform(post("/api/tenants/" + id + "/first-admin/password").with(token("carol", "auditor"))).andExpect(status().isForbidden());
        mvc.perform(post("/api/tenants/" + id + "/credential")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/tenants/" + id + "/first-admin/password")).andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("a change of hosts tells the identity provider only after the identity step is done")
    void hostsChangeAfterIdentity() throws Exception {
        String id = create();

        // Before the identity step: the step itself will use the hosts as they are then.
        patchBody(id, "{\"addHosts\":[\"before-" + id + ".example.org\"]}");
        verify(hostsChanged, never()).run(argThat(tenant -> true));

        store.update(id, tenant -> tenant.withIdentity(new Identity("t-" + id, null, List.of())));
        patchBody(id, "{\"addHosts\":[\"after-" + id + ".example.org\"]}");
        verify(hostsChanged, times(1)).run(argThat((Tenant tenant) -> tenant.id().equals(id)
                && tenant.hosts().contains("after-" + id + ".example.org") && tenant.hosts().contains("before-" + id + ".example.org")));

        // A change of anything else does not.
        patchBody(id, "{\"name\":\"Renamed\"}");
        verify(hostsChanged, times(1)).run(argThat(tenant -> true));
        assertThat(store.get(id).name()).isEqualTo("Renamed");

        patchBody(id, "{\"removeHosts\":[\"before-" + id + ".example.org\"]}");
        verify(hostsChanged, times(2)).run(argThat(tenant -> true));
    }
}
