package com.elioo.tenants.flags;

import java.time.Duration;
import java.util.Map;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.ReactorClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.lifecycle.StepFailedException;

import tools.jackson.databind.JsonNode;

/**
 * What the registry asks of the flags server's tenant API (T§5.7): set a tenant's route overrides, and remove them all.
 * Both calls are idempotent. A failure's message names the status only, never a body, the URL or the token.
 */
public class FlagsClient {

    private final RegistryProperties.Flags settings;
    private final RestClient client;

    public FlagsClient(RegistryProperties.Flags settings) {
        this.settings = settings;
        ReactorClientHttpRequestFactory factory = new ReactorClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(5));
        this.client = RestClient.builder().requestFactory(factory).build();
    }

    /** True when a flags server is configured. */
    public boolean enabled() {
        return settings.enabled();
    }

    /** Sets the tenant's overrides; an unchanged one stays as it is. */
    public void setOverrides(String slug, Map<String, Boolean> overrides) {
        exchange(() -> client.put()
                .uri(base() + "/flags/tenants/{slug}/overrides", slug)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + settings.token())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("overrides", overrides))
                .exchange((request, response) -> status(response.getStatusCode().value()), true));
    }

    /** Removes every override of the tenant; answers how many there were. */
    public int removeAll(String slug) {
        JsonNode body = exchange(() -> client.delete()
                .uri(base() + "/flags/tenants/{slug}", slug)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + settings.token())
                .exchange((request, response) -> {
                    status(response.getStatusCode().value());
                    return response.bodyTo(JsonNode.class);
                }, true));
        return body == null ? 0 : body.path("removed").asInt(0);
    }

    private String base() {
        String url = settings.url();
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static Object status(int status) {
        if (status < 200 || status > 299) {
            throw new StepFailedException("flags server answered " + status);
        }
        return null;
    }

    private static <T> T exchange(java.util.function.Supplier<T> call) {
        try {
            return call.get();
        } catch (StepFailedException failed) {
            throw failed;
        } catch (RestClientException unreachable) {
            // The cause can carry the URL and its userinfo: it is dropped.
            throw new StepFailedException("flags server unreachable");
        }
    }
}
