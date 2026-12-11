package com.elioo.tenants.support;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.StringJoiner;
import java.util.function.Consumer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * What the identity tests ask of Keycloak without going through the registry's own code: the admin REST API and the
 * token endpoints, with plain HTTP, so a test never trusts the code it tests.
 */
public final class KeycloakProbe {

    /** A status and a JSON body (an empty object when there is none). */
    public record Reply(int status, JsonNode body) {
    }

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private KeycloakProbe() {
    }

    private static String base() {
        return KeycloakContainer.url();
    }

    private static Reply send(HttpRequest request) {
        try {
            HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
            String body = response.body();
            return new Reply(response.statusCode(), body == null || body.isBlank() ? MAPPER.createObjectNode() : MAPPER.readTree(body));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static String form(Map<String, String> fields) {
        StringJoiner joiner = new StringJoiner("&");
        fields.forEach((key, value) -> joiner.add(URLEncoder.encode(key, StandardCharsets.UTF_8) + "="
                + URLEncoder.encode(value, StandardCharsets.UTF_8)));
        return joiner.toString();
    }

    private static Reply post(String path, Map<String, String> fields, String basicUser, String basicPassword) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base() + path))
                .header("Content-Type", "application/x-www-form-urlencoded");
        if (basicUser != null) {
            builder.header("Authorization", "Basic " + Base64.getEncoder()
                    .encodeToString((basicUser + ":" + basicPassword).getBytes(StandardCharsets.UTF_8)));
        }
        return send(builder.POST(HttpRequest.BodyPublishers.ofString(form(fields))).build());
    }

    private static String adminToken() {
        Reply reply = post("/realms/master/protocol/openid-connect/token", Map.of("grant_type", "password", "client_id", "admin-cli",
                "username", KeycloakContainer.ADMIN_USER, "password", KeycloakContainer.ADMIN_PASSWORD), null, null);
        return reply.body().get("access_token").asString();
    }

    /** An admin call: GET, POST, PUT or DELETE with an optional JSON body, under {@code /admin/realms}. */
    public static Reply admin(String method, String path, JsonNode body) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base() + "/admin/realms" + path))
                .header("Authorization", "Bearer " + adminToken()).header("Content-Type", "application/json");
        HttpRequest.BodyPublisher publisher = body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body));
        return send(builder.method(method, publisher).build());
    }

    public static JsonNode adminGet(String path) {
        Reply reply = admin("GET", path, null);
        if (reply.status() != 200) {
            throw new IllegalStateException("GET " + path + " answered " + reply.status());
        }
        return reply.body();
    }

    public static void createRealm(String realm) {
        ObjectNode body = MAPPER.createObjectNode().put("realm", realm).put("enabled", true);
        Reply reply = admin("POST", "", body);
        if (reply.status() != 201 && reply.status() != 409) {
            throw new IllegalStateException("creating realm answered " + reply.status());
        }
    }

    public static JsonNode client(String realm, String clientId) {
        JsonNode found = adminGet("/" + realm + "/clients?clientId=" + URLEncoder.encode(clientId, StandardCharsets.UTF_8));
        if (found.isEmpty()) {
            throw new IllegalStateException("no client " + clientId + " in " + realm);
        }
        return found.get(0);
    }

    /** Changes a client's representation with {@code change}. */
    public static void updateClient(String realm, String clientId, Consumer<ObjectNode> change) {
        ObjectNode client = (ObjectNode) adminGet("/" + realm + "/clients/" + client(realm, clientId).get("id").asString());
        change.accept(client);
        Reply reply = admin("PUT", "/" + realm + "/clients/" + client.get("id").asString(), client);
        if (reply.status() != 204) {
            throw new IllegalStateException("updating the client answered " + reply.status());
        }
    }

    public static String clientSecret(String realm, String clientId) {
        return adminGet("/" + realm + "/clients/" + client(realm, clientId).get("id").asString() + "/client-secret")
                .get("value").asString();
    }

    public static JsonNode user(String realm, String username) {
        JsonNode found = adminGet("/" + realm + "/users?username=" + URLEncoder.encode(username, StandardCharsets.UTF_8) + "&exact=true");
        return found.isEmpty() ? null : found.get(0);
    }

    /**
     * Makes a user able to sign in with a password grant: a permanent password, a complete profile and no required action.
     */
    public static void makeLoginReady(String realm, String username, String password) {
        ObjectNode user = (ObjectNode) user(realm, username);
        String id = user.get("id").asString();
        ObjectNode credential = MAPPER.createObjectNode().put("type", "password").put("value", password).put("temporary", false);
        if (admin("PUT", "/" + realm + "/users/" + id + "/reset-password", credential).status() != 204) {
            throw new IllegalStateException("setting the password failed");
        }
        user.put("firstName", "First").put("lastName", "Last").put("emailVerified", true);
        user.set("requiredActions", MAPPER.createArrayNode());
        if (admin("PUT", "/" + realm + "/users/" + id, user).status() != 204) {
            throw new IllegalStateException("completing the profile failed");
        }
    }

    public static Reply passwordGrant(String realm, String clientId, String secret, String username, String password, String scope) {
        return post("/realms/" + realm + "/protocol/openid-connect/token", Map.of("grant_type", "password", "username", username,
                "password", password, "scope", scope), clientId, secret);
    }

    public static Reply clientCredentials(String realm, String clientId, String secret) {
        return post("/realms/" + realm + "/protocol/openid-connect/token", Map.of("grant_type", "client_credentials"), clientId, secret);
    }

    public static Reply introspect(String realm, String clientId, String secret, String token) {
        return post("/realms/" + realm + "/protocol/openid-connect/token/introspect", Map.of("token", token), clientId, secret);
    }

    /** The claims of a token's payload. */
    public static JsonNode claims(String jwt) {
        return MAPPER.readTree(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]));
    }

    public static ArrayNode array() {
        return MAPPER.createArrayNode();
    }
}
