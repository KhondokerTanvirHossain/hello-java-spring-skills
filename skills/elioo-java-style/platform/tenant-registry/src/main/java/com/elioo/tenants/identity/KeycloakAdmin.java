package com.elioo.tenants.identity;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.ReactorClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.elioo.tenants.config.RegistryProperties;
import com.elioo.tenants.lifecycle.StepFailedException;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * What the registry asks of Keycloak's admin REST API and the overlay does not own: organizations, users, client
 * secrets and deletes. Every {@code ensure} and {@code delete} is idempotent, so a step that crashed halfway runs again
 * and finishes: an existing alias answers its id, a user that is a member already is done, a 404 on a delete is done.
 * The admin signs in with a password grant on {@code adminRealm/admin-cli}; the token is reused until 30 seconds before
 * it expires, or until a call answers 401, which signs in again once. A failure's message names the call and the status,
 * never a body or a credential.
 */
public class KeycloakAdmin {

    /**
     * The user attribute that marks a user the registry created (F4): set once, when the user is made, and never on a user
     * that existed. Only such a user may be deleted with its organization, or have a password reset by the registry. The
     * realm's User Profile declares it, visible to and editable by admins only.
     */
    public static final String CREATED_BY = "elioo-tenant-registry";
    /** The value of {@link #CREATED_BY}. */
    public static final String CREATED = "created";
    /** Realm roles of the platform's own staff: a user holding one is never attached to a tenant. */
    static final List<String> PLATFORM_ROLES = List.of("platform-admin", "platform-auditor");

    private static final Duration EARLY = Duration.ofSeconds(30);
    private static final int PAGE = 200;

    private record Reply(int status, JsonNode body, String location) {
    }

    private final RegistryProperties.Keycloak settings;
    private final Clock clock;
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final RestClient client;
    private String token;
    private Instant tokenExpires = Instant.MIN;

    public KeycloakAdmin(RegistryProperties.Keycloak settings, Clock clock) {
        this.settings = settings;
        this.clock = clock;
        ReactorClientHttpRequestFactory factory = new ReactorClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(Duration.ofSeconds(60));
        this.client = RestClient.builder().requestFactory(factory).build();
    }

    // --- realms --------------------------------------------------------------------------------

    /** Whether the realm exists. */
    public boolean realmExists(String realm) {
        Reply reply = call(HttpMethod.GET, "/" + enc(realm), null);
        if (reply.status() == 404) {
            return false;
        }
        expect("read realm", reply, 200);
        return true;
    }

    /** Deletes the realm with everything in it; a realm that is not there is done. */
    public void deleteRealm(String realm) {
        Reply reply = call(HttpMethod.DELETE, "/" + enc(realm), null);
        if (reply.status() != 404) {
            expect("delete realm", reply, 204);
        }
    }

    // --- clients -------------------------------------------------------------------------------

    private Optional<String> clientUuid(String realm, String clientId) {
        Reply reply = call(HttpMethod.GET, "/" + enc(realm) + "/clients?clientId=" + enc(clientId), null);
        if (reply.status() == 404) {
            return Optional.empty();
        }
        expect("find client", reply, 200);
        for (JsonNode found : reply.body()) {
            if (clientId.equals(found.path("clientId").asString())) {
                return Optional.of(found.get("id").asString());
            }
        }
        return Optional.empty();
    }

    private String requireClient(String realm, String clientId) {
        return clientUuid(realm, clientId).orElseThrow(() -> new StepFailedException("client " + clientId + " is not in realm " + realm));
    }

    /** Sets the secret of a client, so every tenant realm's gateway client has the system's one. */
    public void setClientSecret(String realm, String clientId, String secret) {
        String uuid = requireClient(realm, clientId);
        Reply current = call(HttpMethod.GET, "/" + enc(realm) + "/clients/" + uuid, null);
        expect("read client", current, 200);
        ObjectNode representation = (ObjectNode) current.body();
        representation.put("secret", secret);
        expect("set client secret", call(HttpMethod.PUT, "/" + enc(realm) + "/clients/" + uuid, representation), 204);
    }

    /**
     * Takes from the gateway client of a tenant realm the redirect URI, post-logout redirect URI and web origin of every
     * host the tenant no longer has (the overlay only adds them). Only an entry built from the gateway origin goes:
     * {@code <origin>/login/oauth2/code/tenant-<slug>}, {@code <origin>/} and {@code <origin>}, where {@code <origin>} is
     * {@code gatewayOrigin} with some host in place of {@code {host}} and that host is not one of {@code hosts}. Anything else
     * on the client (an entry an operator added) is kept.
     *
     * @param gatewayOrigin {@code keycloak.gateway-origin}, with {@code {host}} in it
     * @return the entries removed, each {@code <field> <value>}; empty when nothing was stale (no write then)
     */
    public List<String> removeStaleGatewayOrigins(String realm, String clientId, String gatewayOrigin, String tenantId,
            List<String> hosts) {
        int at = gatewayOrigin.indexOf("{host}");
        if (at < 0) {
            throw new StepFailedException("keycloak.gateway-origin has no {host}");
        }
        Pattern built = Pattern.compile(Pattern.quote(gatewayOrigin.substring(0, at)) + "[^/]+?"
                + Pattern.quote(gatewayOrigin.substring(at + "{host}".length())));
        Set<String> current = new HashSet<>();
        hosts.forEach(host -> current.add(gatewayOrigin.replace("{host}", host)));
        Predicate<String> stale = origin -> built.matcher(origin).matches() && !current.contains(origin);
        String redirectPath = "/login/oauth2/code/tenant-" + tenantId;

        String uuid = requireClient(realm, clientId);
        Reply reply = call(HttpMethod.GET, "/" + enc(realm) + "/clients/" + uuid, null);
        expect("read client", reply, 200);
        ObjectNode representation = (ObjectNode) reply.body();
        List<String> removed = new ArrayList<>();
        List<String> redirects = new ArrayList<>();
        representation.path("redirectUris").forEach(node -> {
            String uri = node.asString();
            if (uri.endsWith(redirectPath) && stale.test(uri.substring(0, uri.length() - redirectPath.length()))) {
                removed.add("redirectUris " + uri);
            } else {
                redirects.add(uri);
            }
        });
        List<String> origins = new ArrayList<>();
        representation.path("webOrigins").forEach(node -> {
            String origin = node.asString();
            if (stale.test(origin)) {
                removed.add("webOrigins " + origin);
            } else {
                origins.add(origin);
            }
        });
        List<String> postLogout = new ArrayList<>();
        String joined = representation.path("attributes").path("post.logout.redirect.uris").asString("");
        for (String uri : joined.split("##")) {
            if (uri.isEmpty()) {
                continue;
            }
            if (uri.endsWith("/") && stale.test(uri.substring(0, uri.length() - 1))) {
                removed.add("post.logout.redirect.uris " + uri);
            } else {
                postLogout.add(uri);
            }
        }
        if (removed.isEmpty()) {
            return removed;
        }
        ArrayNode redirectNode = representation.putArray("redirectUris");
        redirects.forEach(redirectNode::add);
        ArrayNode originNode = representation.putArray("webOrigins");
        origins.forEach(originNode::add);
        ObjectNode attributes = representation.has("attributes") && representation.get("attributes").isObject()
                ? (ObjectNode) representation.get("attributes") : representation.putObject("attributes");
        attributes.put("post.logout.redirect.uris", String.join("##", postLogout));
        expect("remove stale gateway origins", call(HttpMethod.PUT, "/" + enc(realm) + "/clients/" + uuid, representation), 204);
        return removed;
    }

    /** Gives the client a new secret and returns it; the old one stops working. */
    public String rotateClientSecret(String realm, String clientId) {
        String uuid = requireClient(realm, clientId);
        Reply reply = call(HttpMethod.POST, "/" + enc(realm) + "/clients/" + uuid + "/client-secret", null);
        expect("rotate client secret", reply, 200);
        return reply.body().get("value").asString();
    }

    /** Deletes the client; one that is not there is done. */
    public void deleteClient(String realm, String clientId) {
        Optional<String> uuid = clientUuid(realm, clientId);
        if (uuid.isPresent()) {
            Reply reply = call(HttpMethod.DELETE, "/" + enc(realm) + "/clients/" + uuid.get(), null);
            if (reply.status() != 404) {
                expect("delete client", reply, 204);
            }
        }
    }

    // --- organizations -------------------------------------------------------------------------

    /** The id of the organization with this alias, if there is one. */
    public Optional<String> organizationByAlias(String realm, String alias) {
        Reply search = call(HttpMethod.GET, "/" + enc(realm) + "/organizations?search=" + enc(alias) + "&first=0&max=" + PAGE, null);
        expect("search organizations", search, 200);
        Optional<String> found = aliasIn(search.body(), alias);
        for (int first = 0; found.isEmpty(); first += PAGE) {
            Reply page = call(HttpMethod.GET, "/" + enc(realm) + "/organizations?first=" + first + "&max=" + PAGE, null);
            expect("list organizations", page, 200);
            found = aliasIn(page.body(), alias);
            if (page.body().size() < PAGE) {
                break;
            }
        }
        return found;
    }

    private static Optional<String> aliasIn(JsonNode organizations, String alias) {
        for (JsonNode organization : organizations) {
            if (alias.equals(organization.path("alias").asString())) {
                return Optional.of(organization.get("id").asString());
            }
        }
        return Optional.empty();
    }

    /** The id of the organization with this alias, created with one unverified domain when it is not there. */
    public String ensureOrganization(String realm, String alias, String name, String domain) {
        Optional<String> existing = organizationByAlias(realm, alias);
        if (existing.isPresent()) {
            return existing.get();
        }
        Reply reply = createOrganization(realm, alias, name, domain);
        if (reply.status() == 409) {
            // Another run made it, or the display name is taken by another organization: look again, then use the alias.
            existing = organizationByAlias(realm, alias);
            if (existing.isPresent()) {
                return existing.get();
            }
            reply = createOrganization(realm, alias, alias, domain);
            if (reply.status() == 409) {
                existing = organizationByAlias(realm, alias);
                if (existing.isPresent()) {
                    return existing.get();
                }
            }
        }
        expect("create organization", reply, 201);
        return lastSegment(reply.location());
    }

    private Reply createOrganization(String realm, String alias, String name, String domain) {
        ObjectNode body = mapper.createObjectNode().put("name", name).put("alias", alias).put("enabled", true);
        body.putArray("domains").addObject().put("name", domain).put("verified", false);
        return call(HttpMethod.POST, "/" + enc(realm) + "/organizations", body);
    }

    /** Deletes the organization; one that is not there is done. Its members stay as users. */
    public void deleteOrganization(String realm, String organizationId) {
        Reply reply = call(HttpMethod.DELETE, "/" + enc(realm) + "/organizations/" + enc(organizationId), null);
        if (reply.status() != 404) {
            expect("delete organization", reply, 204);
        }
    }

    /** The ids of the organization's members; none when the organization is not there. */
    public List<String> organizationMembers(String realm, String organizationId) {
        List<String> ids = new ArrayList<>();
        for (int first = 0;; first += PAGE) {
            Reply page = call(HttpMethod.GET,
                    "/" + enc(realm) + "/organizations/" + enc(organizationId) + "/members?first=" + first + "&max=" + PAGE, null);
            if (page.status() == 404) {
                return ids;
            }
            expect("list organization members", page, 200);
            page.body().forEach(member -> ids.add(member.get("id").asString()));
            if (page.body().size() < PAGE) {
                return ids;
            }
        }
    }

    /** How many organizations the user belongs to. */
    public int organizationsOf(String realm, String userId) {
        Reply reply = call(HttpMethod.GET, "/" + enc(realm) + "/organizations/members/" + enc(userId) + "/organizations", null);
        if (reply.status() == 404) {
            return 0;
        }
        expect("read organizations of a user", reply, 200);
        return reply.body().size();
    }

    /** Makes the user a member of the organization; one who is a member already is done. */
    public void addMember(String realm, String organizationId, String userId) {
        Reply reply = call(HttpMethod.POST, "/" + enc(realm) + "/organizations/" + enc(organizationId) + "/members",
                mapper.valueToTree(userId));
        if (reply.status() != 409) {
            expect("add organization member", reply, 201);
        }
    }

    // --- users ---------------------------------------------------------------------------------

    private Optional<JsonNode> userNamed(String realm, String username) {
        Reply reply = call(HttpMethod.GET, "/" + enc(realm) + "/users?username=" + enc(username) + "&exact=true", null);
        expect("find user", reply, 200);
        for (JsonNode user : reply.body()) {
            if (username.equalsIgnoreCase(user.path("username").asString())) {
                return Optional.of(user);
            }
        }
        return Optional.empty();
    }

    /** The user whose email is this one, ignoring case; the realm keeps one user per email. */
    private Optional<JsonNode> userWithEmail(String realm, String email) {
        Reply reply = call(HttpMethod.GET, "/" + enc(realm) + "/users?email=" + enc(email.toLowerCase(Locale.ROOT)) + "&exact=true", null);
        expect("find user", reply, 200);
        for (JsonNode user : reply.body()) {
            if (email.equalsIgnoreCase(user.path("email").asString(""))) {
                return Optional.of(user);
            }
        }
        return Optional.empty();
    }

    /** The user is the first admin's only when the email is the same: a username alone is not an identity across tenants. */
    private static String idOfSamePerson(JsonNode user, String username, String email) {
        if (!email.equalsIgnoreCase(user.path("email").asString(""))) {
            throw new StepFailedException("seed-admin: username " + username + " belongs to another user in the shared realm");
        }
        return user.get("id").asString();
    }

    /**
     * The id of the first admin's user, created with this username, the required action UPDATE_PASSWORD and the attribute
     * {@link #CREATED_BY} when no user has this email. It has the realm role either way. A user is matched by email
     * (ignoring case), whatever its username: the person who is the first admin of two organizations under two usernames is
     * one user, and the realm keeps one user per email. A user with this username and another email is another person (one
     * username can belong to different people in different tenants of the shared realm) and is refused. A user holding a
     * platform role ({@link #PLATFORM_ROLES}) is refused too: a platform account is not a tenant's to own.
     *
     * @throws StepFailedException when the username belongs to a user with another email, or the user holds a platform
     *                             role; nothing is changed then
     */
    public String ensureUser(String realm, String username, String email, String realmRole) {
        Optional<JsonNode> existing = userWithEmail(realm, email).or(() -> userNamed(realm, username));
        String id;
        if (existing.isPresent()) {
            id = idOfSamePerson(existing.get(), username, email);
            refusePlatformAccount(realm, id, existing.get().path("username").asString(username));
        } else {
            ensureCreatedByAttribute(realm);
            ObjectNode body = mapper.createObjectNode().put("username", username).put("email", email).put("enabled", true)
                    .put("emailVerified", false);
            body.putArray("requiredActions").add("UPDATE_PASSWORD");
            body.putObject("attributes").putArray(CREATED_BY).add(CREATED);
            Reply reply = call(HttpMethod.POST, "/" + enc(realm) + "/users", body);
            if (reply.status() == 409) {
                // Made meanwhile by another run: the same lookups again.
                JsonNode raced = userWithEmail(realm, email).or(() -> userNamed(realm, username))
                        .orElseThrow(() -> new StepFailedException("user could not be created: conflict"));
                id = idOfSamePerson(raced, username, email);
                refusePlatformAccount(realm, id, raced.path("username").asString(username));
            } else {
                expect("create user", reply, 201);
                id = lastSegment(reply.location());
            }
        }
        Reply role = call(HttpMethod.GET, "/" + enc(realm) + "/roles/" + enc(realmRole), null);
        if (role.status() == 404) {
            throw new StepFailedException("realm " + realm + " has no role " + realmRole);
        }
        expect("read role", role, 200);
        ArrayNode mapping = mapper.createArrayNode().add(role.body());
        expect("map role", call(HttpMethod.POST, "/" + enc(realm) + "/users/" + id + "/role-mappings/realm", mapping), 204);
        return id;
    }

    /** Refuses a user who holds a platform role, directly or through a composite role or a group. */
    private void refusePlatformAccount(String realm, String userId, String username) {
        Reply roles = call(HttpMethod.GET, "/" + enc(realm) + "/users/" + enc(userId) + "/role-mappings/realm/composite", null);
        expect("read the roles of a user", roles, 200);
        for (JsonNode role : roles.body()) {
            String name = role.path("name").asString("");
            if (PLATFORM_ROLES.contains(name)) {
                throw new StepFailedException("seed-admin: user " + username + " holds the realm role " + name
                        + "; a platform account is never a tenant's first admin");
            }
        }
    }

    /**
     * Declares {@link #CREATED_BY} in the realm's User Profile when it is not there, visible to and editable by admins only:
     * Keycloak drops an attribute its User Profile does not declare. Nothing else of the profile changes.
     */
    private void ensureCreatedByAttribute(String realm) {
        Reply profile = call(HttpMethod.GET, "/" + enc(realm) + "/users/profile", null);
        expect("read the user profile", profile, 200);
        JsonNode attributes = profile.body().path("attributes");
        for (JsonNode attribute : attributes) {
            if (CREATED_BY.equals(attribute.path("name").asString())) {
                return;
            }
        }
        if (!attributes.isArray()) {
            throw new StepFailedException("keycloak read the user profile without attributes");
        }
        ObjectNode declared = ((ArrayNode) attributes).addObject().put("name", CREATED_BY)
                .put("displayName", "Created by the tenant registry").put("multivalued", false);
        ObjectNode permissions = declared.putObject("permissions");
        permissions.putArray("view").add("admin");
        permissions.putArray("edit").add("admin");
        expect("declare the registry's user attribute", call(HttpMethod.PUT, "/" + enc(realm) + "/users/profile", profile.body()), 200);
    }

    /** The user's username, which is the tenant's first admin username unless an existing user was matched by email. */
    public String usernameOf(String realm, String userId) {
        Reply reply = call(HttpMethod.GET, "/" + enc(realm) + "/users/" + enc(userId), null);
        expect("read user", reply, 200);
        return reply.body().path("username").asString();
    }

    /** Whether the registry created the user ({@link #CREATED_BY}); false for a user that is not there. */
    public boolean createdByRegistry(String realm, String userId) {
        Reply reply = call(HttpMethod.GET, "/" + enc(realm) + "/users/" + enc(userId), null);
        if (reply.status() == 404) {
            return false;
        }
        expect("read user", reply, 200);
        for (JsonNode value : reply.body().path("attributes").path(CREATED_BY)) {
            if (CREATED.equals(value.asString())) {
                return true;
            }
        }
        return false;
    }

    /** Sets a new temporary password (24 random characters) on the user and returns it; the user must change it. */
    public String resetTemporaryPassword(String realm, String userId) {
        String password = TemporaryPassword.generate();
        ObjectNode body = mapper.createObjectNode().put("type", "password").put("value", password).put("temporary", true);
        expect("reset password", call(HttpMethod.PUT, "/" + enc(realm) + "/users/" + enc(userId) + "/reset-password", body), 204);
        return password;
    }

    /** Deletes the user; one that is not there is done. */
    public void deleteUser(String realm, String userId) {
        Reply reply = call(HttpMethod.DELETE, "/" + enc(realm) + "/users/" + enc(userId), null);
        if (reply.status() != 404) {
            expect("delete user", reply, 204);
        }
    }

    // --- plumbing ------------------------------------------------------------------------------

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String lastSegment(String location) {
        if (location == null || location.isBlank()) {
            throw new StepFailedException("keycloak did not say where it created the object");
        }
        return location.substring(location.lastIndexOf('/') + 1);
    }

    private static void expect(String what, Reply reply, int status) {
        if (reply.status() != status) {
            throw new StepFailedException("keycloak " + what + " answered " + reply.status());
        }
    }

    /** A transport or parse failure: the call and the exception's class only, never a body, a URL with a query or a credential. */
    private static StepFailedException unreachable(String what, Exception cause) {
        return new StepFailedException("keycloak " + what + " could not be reached: " + cause.getClass().getSimpleName());
    }

    /**
     * One admin call. A 401 drops the token and signs in again, once: the admin session can end before the token's expiry
     * (a revoked session, a restarted Keycloak with new keys), and the cached token would fail every call until then.
     */
    private Reply call(HttpMethod method, String path, JsonNode body) {
        String used = token();
        Reply reply = send(method, path, body, used);
        if (reply.status() == 401) {
            forget(used);
            reply = send(method, path, body, token());
        }
        return reply;
    }

    private synchronized void forget(String used) {
        if (used.equals(token)) {
            token = null;
        }
    }

    private Reply send(HttpMethod method, String path, JsonNode body, String bearer) {
        RestClient.RequestBodySpec spec = client.method(method).uri(URI.create(settings.url() + "/admin/realms" + path))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer);
        if (body != null) {
            spec.contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsString(body));
        }
        try {
            return spec.exchange((request, response) -> {
                String text = response.bodyTo(String.class);
                JsonNode parsed = text == null || text.isBlank() ? mapper.createObjectNode() : mapper.readTree(text);
                URI location = response.getHeaders().getLocation();
                return new Reply(response.getStatusCode().value(), parsed, location == null ? null : location.toString());
            });
        } catch (RestClientException | JacksonException e) {
            throw unreachable("admin call", e);
        }
    }

    private synchronized String token() {
        if (token != null && clock.instant().isBefore(tokenExpires.minus(EARLY))) {
            return token;
        }
        if (settings.adminPassword() == null || settings.adminPassword().isEmpty()) {
            throw new StepFailedException("the Keycloak admin password is not configured");
        }
        String form = "grant_type=password&client_id=admin-cli&username=" + enc(settings.adminUser())
                + "&password=" + enc(settings.adminPassword());
        Reply reply;
        try {
            reply = client.post().uri(URI.create(settings.url() + "/realms/" + enc(settings.adminRealm()) + "/protocol/openid-connect/token"))
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED).body(form).exchange((request, response) -> {
                        String text = response.bodyTo(String.class);
                        return new Reply(response.getStatusCode().value(), text == null || text.isBlank() ? mapper.createObjectNode() : mapper.readTree(text), null);
                    });
        } catch (RestClientException | JacksonException e) {
            throw unreachable("admin sign-in", e);
        }
        if (reply.status() != 200) {
            throw new StepFailedException("keycloak admin sign-in answered " + reply.status());
        }
        token = reply.body().get("access_token").asString();
        tokenExpires = clock.instant().plusSeconds(reply.body().path("expires_in").asLong(60));
        return token;
    }
}
