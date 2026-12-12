package com.elioo.flags.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.flags.kit.core.flags.FlagDocument;

import tools.jackson.databind.JsonNode;

/** The tenant API (T§5.7, chain 3): overrides as ff4j properties, written as the registry, read by the kit's client. */
@DisplayName("Tenant overrides API")
class TenantOverridesIntegrationTest extends AbstractTenantTest {

    private String overridesPath() {
        return "/flags/tenants/" + slug + "/overrides";
    }

    private static String body(String uid, boolean value) {
        return "{\"overrides\":{\"" + uid + "\":" + value + "}}";
    }

    private JsonNode tree(HttpResponse<String> answer) {
        return json.readTree(answer.body());
    }

    @Test
    @DisplayName("the property feed holds tenant.<slug>.<route>, and the kit's refresher filter (forService) keeps it")
    void propertyFeedShowsTheOverride() {
        String uid = route("feed");
        String service = "svc-" + tag;

        HttpResponse<String> put = send("PUT", overridesPath(), TENANT_TOKEN, body(uid, false));

        assertThat(put.statusCode()).isEqualTo(200);
        assertThat(tree(put).at("/set").asInt()).isEqualTo(1);
        assertThat(tree(put).at("/unchanged").asInt()).isZero();
        HttpResponse<String> feed = send("GET", "/ff4j/propertyStore/properties", READ_TOKEN, null);
        assertThat(feed.statusCode()).isEqualTo(200);
        HttpResponse<String> group = send("GET", "/ff4j/store/groups/" + service, READ_TOKEN, null);
        assertThat(group.statusCode()).isEqualTo(200);
        FlagDocument document = FlagDocument.forService(service, group.body(), feed.body());
        assertThat(document.features()).containsKey(uid);
        assertThat(document.properties()).containsEntry("tenant." + slug + "." + uid, "false");
        assertThat(tree(feed).toString()).contains("\"fixedValues\"");
        HttpResponse<String> read = send("GET", overridesPath(), TENANT_TOKEN, null);
        assertThat(read.statusCode()).isEqualTo(200);
        assertThat(tree(read).at("/" + uid.replace("/", "~1")).asBoolean(true)).isFalse();
    }

    @Test
    @DisplayName("writes are audited as tenant-registry, SYSTEM, on the PROPERTY: CREATE, UPDATE, DELETE")
    void overridesAreAuditedAsTheRegistry() {
        String uid = route("audit");
        String name = "tenant." + slug + "." + uid;

        send("PUT", overridesPath(), TENANT_TOKEN, body(uid, false));
        send("PUT", overridesPath(), TENANT_TOKEN, body(uid, true));
        send("DELETE", "/flags/tenants/" + slug, TENANT_TOKEN, null);

        List<Map<String, Object>> rows = auditRows(name);
        assertThat(rows).extracting(row -> row.get("action")).containsExactly("CREATE", "UPDATE", "DELETE");
        assertThat(rows).allSatisfy(row -> assertThat(row).containsEntry("actor", "tenant-registry")
                .containsEntry("actor_type", "SYSTEM").containsEntry("target_type", "PROPERTY"));
    }

    @Test
    @DisplayName("the read token, the register token and no token are 401 on the tenant API, and nothing is written")
    void readTokenCannotWriteOverrides() {
        String uid = route("tokens");

        for (String token : new String[] {READ_TOKEN, REGISTER_TOKEN, "wrong-token-wrong-token-wrong-token-xx", null}) {
            assertThat(send("PUT", overridesPath(), token, body(uid, false)).statusCode()).isEqualTo(401);
            assertThat(send("GET", overridesPath(), token, null).statusCode()).isEqualTo(401);
            assertThat(send("DELETE", "/flags/tenants/" + slug, token, null).statusCode()).isEqualTo(401);
        }
        assertThat(rawProperties.existProperty("tenant." + slug + "." + uid)).isFalse();
    }

    @Test
    @DisplayName("the tenant token does not open the read API or registration")
    void tenantTokenOpensNothingElse() {
        assertThat(send("GET", "/ff4j/propertyStore/properties", TENANT_TOKEN, null).statusCode()).isEqualTo(401);
        assertThat(send("POST", "/flags/registrations", TENANT_TOKEN, "{}").statusCode()).isEqualTo(401);
    }

    @Test
    @DisplayName("a service named tenant cannot register: 400 FIELD_INVALID, service: reserved")
    void serviceNamedTenantRefused() {
        HttpResponse<String> answer = send("POST", "/flags/registrations", REGISTER_TOKEN,
                "{\"service\":\"tenant\",\"routes\":[],\"switches\":[]}");

        assertThat(answer.statusCode()).isEqualTo(400);
        assertThat(tree(answer).at("/error/code").asString()).isEqualTo("FIELD_INVALID");
        assertThat(answer.body()).contains("service: reserved");
    }

    @Test
    @DisplayName("overrides are not on the stale page, which lists a property no service registered")
    void overridesAreNotStale() {
        String uid = route("stale");
        rawProperties.createProperty(new org.ff4j.property.PropertyString("t9-plain-" + tag, "v"));
        send("PUT", overridesPath(), TENANT_TOKEN, body(uid, false));

        HttpResponse<String> page = signInAsAdmin().get("/flags/stale");

        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains("t9-plain-" + tag).doesNotContain("tenant." + slug);
    }

    @Test
    @DisplayName("a registration of the route leaves the override as it is")
    void registrationKeepsOverrides() {
        String service = "svc-" + tag;
        String uid = "route.GET./" + tag + "/kept";
        String registration = "{\"service\":\"" + service + "\",\"routes\":[{\"flag\":\"" + uid
                + "\",\"released\":true}],\"switches\":[]}";
        assertThat(send("POST", "/flags/registrations", REGISTER_TOKEN, registration).statusCode()).isEqualTo(200);
        send("PUT", overridesPath(), TENANT_TOKEN, body(uid, false));

        assertThat(send("POST", "/flags/registrations", REGISTER_TOKEN, registration).statusCode()).isEqualTo(200);

        assertThat(rawProperties.readProperty("tenant." + slug + "." + uid).asString()).isEqualTo("false");
        assertThat(auditRows("tenant." + slug + "." + uid)).hasSize(1);
    }

    @Test
    @DisplayName("DELETE removes the tenant's overrides and answers the count; again, it answers 0")
    void deleteIsIdempotent() {
        String first = route("one");
        String second = route("two");
        send("PUT", overridesPath(), TENANT_TOKEN, "{\"overrides\":{\"" + first + "\":false,\"" + second + "\":true}}");

        HttpResponse<String> once = send("DELETE", "/flags/tenants/" + slug, TENANT_TOKEN, null);
        HttpResponse<String> twice = send("DELETE", "/flags/tenants/" + slug, TENANT_TOKEN, null);

        assertThat(once.statusCode()).isEqualTo(200);
        assertThat(tree(once).at("/removed").asInt()).isEqualTo(2);
        assertThat(twice.statusCode()).isEqualTo(200);
        assertThat(tree(twice).at("/removed").asInt()).isZero();
        assertThat(tree(send("GET", overridesPath(), TENANT_TOKEN, null)).size()).isZero();
    }

    @Test
    @DisplayName("an unknown feature, a name over 100 characters, a bad slug and a bad body are 400 FIELD_INVALID")
    void refusalsAre400() {
        String known = route("known");
        String longUid = "route.GET./" + tag + "/" + "x".repeat(70);
        rawFeatures.create(new org.ff4j.core.Feature(longUid, true, "d", "svc-" + tag));

        List<HttpResponse<String>> answers = List.of(
                send("PUT", overridesPath(), TENANT_TOKEN,
                        "{\"overrides\":{\"" + known + "\":false,\"route.GET./nothing-" + tag + "\":true}}"),
                send("PUT", overridesPath(), TENANT_TOKEN, body(longUid, false)),
                send("PUT", "/flags/tenants/Bad_Slug/overrides", TENANT_TOKEN, body(known, false)),
                send("GET", "/flags/tenants/x/overrides", TENANT_TOKEN, null),
                send("DELETE", "/flags/tenants/Bad_Slug", TENANT_TOKEN, null),
                send("PUT", overridesPath(), TENANT_TOKEN, "{}"),
                send("PUT", overridesPath(), TENANT_TOKEN, "{\"overrides\":{\"" + known + "\":null}}"));

        for (HttpResponse<String> answer : answers) {
            assertThat(answer.statusCode()).as(answer.body()).isEqualTo(400);
            assertThat(tree(answer).at("/error/code").asString()).isEqualTo("FIELD_INVALID");
        }
        assertThat(answers.get(1).body()).contains("name longer than 100 characters");
        assertThat(rawProperties.listPropertyNames()).noneMatch(name -> name.startsWith("tenant." + slug + "."));
    }

    @Test
    @DisplayName("a path the tenant API does not have is 404 with the tenant token")
    void otherPathsAre404() {
        assertThat(send("POST", overridesPath(), TENANT_TOKEN, "{}").statusCode()).isEqualTo(404);
        assertThat(send("GET", "/flags/tenants/" + slug, TENANT_TOKEN, null).statusCode()).isEqualTo(404);
    }
}
