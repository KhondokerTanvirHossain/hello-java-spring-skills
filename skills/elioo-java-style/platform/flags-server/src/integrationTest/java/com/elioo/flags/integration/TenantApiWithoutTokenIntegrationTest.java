package com.elioo.flags.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** No FLAGS_TENANT_TOKENS: the server is as before, and the tenant API answers 401 to everyone. */
@DisplayName("Tenant API without a tenant token configured")
class TenantApiWithoutTokenIntegrationTest extends AbstractFlagsServerTest {

    @Test
    @DisplayName("every request is 401, whatever token it carries")
    void noTenantTokenConfiguredAnswers401() throws Exception {
        for (String token : new String[] {null, READ_TOKEN, REGISTER_TOKEN, "", "tenant-token-dddddddddddddddddddddddddd"}) {
            for (String[] call : new String[][] {{"GET", "/flags/tenants/acme/overrides"},
                    {"PUT", "/flags/tenants/acme/overrides"}, {"DELETE", "/flags/tenants/acme"}}) {
                HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl() + call[1]))
                        .method(call[0], call[0].equals("PUT") ? HttpRequest.BodyPublishers.ofString("{}")
                                : HttpRequest.BodyPublishers.noBody());
                if (token != null) {
                    request.header("Authorization", "Bearer " + token);
                }

                HttpResponse<String> answer = HttpClient.newHttpClient().send(request.build(),
                        HttpResponse.BodyHandlers.ofString());

                assertThat(answer.statusCode()).as(call[0] + " " + call[1]).isEqualTo(401);
            }
        }
    }
}
