package com.elioo.flags.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import org.ff4j.core.FeatureStore;
import org.ff4j.springjdbc.store.FeatureStoreSpringJdbc;
import org.ff4j.springjdbc.store.PropertyStoreSpringJdbc;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.elioo.flags.api.BodyLimitFilter;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Registration over HTTP (§5.3): create-only, audited as the service, one service at a time, and
 * nothing written for a refused body.
 */
@DisplayName("Registration endpoint")
class RegistrationIntegrationTest extends AbstractFlagsServerTest {

    private static final String REGISTRATIONS = "/flags/registrations";
    private static final String SERVICE = "appointments";

    private final HttpClient http = HttpClient.newHttpClient();
    /** Every uid a test registered, for the clean-up. */
    private final List<String> uids = new ArrayList<>();

    @Autowired
    private JsonMapper json;
    @Autowired
    private FeatureStore featureStore;
    @Autowired
    private FeatureStoreSpringJdbc rawFeatures;
    @Autowired
    private PropertyStoreSpringJdbc rawProperties;

    @AfterEach
    void cleanUp() {
        for (String uid : uids) {
            if (rawFeatures.exist(uid)) {
                rawFeatures.delete(uid);
            }
            if (rawProperties.existProperty(uid)) {
                rawProperties.deleteProperty(uid);
            }
            ownerJdbc().sql("DELETE FROM flags.audit_event WHERE target = :t").param("t", uid).update();
            ownerJdbc().sql("DELETE FROM flags.flag_registration WHERE uid = :t").param("t", uid).update();
        }
        ownerJdbc().sql("DELETE FROM flags.audit_event WHERE target = :t").param("t", SERVICE).update();
    }

    @Test
    @DisplayName("what a registration creates is audited as the service: CREATE, registration:<service>, REGISTRATION")
    void registrationIsAuditedAsTheService() throws Exception {
        String route = route();
        String switchName = switchName();

        HttpResponse<String> answer = register(body(SERVICE, List.of(routeOf(route, true)),
                List.of(switchOf(switchName, List.of("plain", "refund"), "refund"))));

        assertThat(answer.statusCode()).isEqualTo(200);
        assertThat(result(answer)).isEqualTo(Map.of("created", 2, "released", 0, "unchanged", 0));
        for (String[] target : new String[][] {{route, "FEATURE"}, {switchName, "PROPERTY"}}) {
            List<Map<String, Object>> rows = rows(target[0]);
            assertThat(rows).as(target[0]).hasSize(1);
            assertThat(rows.get(0)).containsEntry("action", "CREATE").containsEntry("target_type", target[1])
                    .containsEntry("actor", "registration:" + SERVICE).containsEntry("actor_type", "REGISTRATION");
        }
        assertThat(rawFeatures.read(route).getGroup()).isEqualTo(SERVICE);
        assertThat(rawProperties.readProperty(switchName).asString()).isEqualTo("refund");
        assertThat(ownerJdbc().sql("SELECT count(*) FROM flags.flag_registration WHERE uid IN (:a, :b)")
                .param("a", route).param("b", switchName).query(Long.class).single()).isEqualTo(2);
    }

    @Test
    @DisplayName("two instances of one service registering together both get 200, and each flag is created once (Review Focus 1)")
    void concurrentRegistrationsOfOneServiceCreateEachFlagOnce() throws Exception {
        List<Map<String, Object>> routes = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            routes.add(routeOf(route(), i % 2 == 0));
        }
        List<Map<String, Object>> switches = List.of(switchOf(switchName(), List.of("a", "b"), "a"),
                switchOf(switchName(), List.of("x"), "x"));
        String body = body(SERVICE, routes, switches);

        for (int round = 0; round < 3; round++) {
            cleanUp();
            CompletableFuture<HttpResponse<String>> first = http.sendAsync(request(body), HttpResponse.BodyHandlers.ofString());
            CompletableFuture<HttpResponse<String>> second = http.sendAsync(request(body), HttpResponse.BodyHandlers.ofString());

            List<Map<String, Integer>> results = new ArrayList<>();
            for (HttpResponse<String> answer : List.of(first.join(), second.join())) {
                assertThat(answer.statusCode()).as("round %d: %s", round, answer.body()).isEqualTo(200);
                results.add(result(answer));
            }
            assertThat(results.get(0).get("created") + results.get(1).get("created")).isEqualTo(uids.size());
            for (String uid : uids) {
                assertThat(rows(uid)).as(uid).filteredOn(row -> "CREATE".equals(row.get("action"))).hasSize(1);
            }
        }
    }

    @Test
    @DisplayName("bad input is 400 FIELD_INVALID naming each field, and nothing is written")
    void badInputIs400AndWritesNothing() throws Exception {
        Map<String, Long> before = counts();
        String good = route();
        String tooLong = "route." + "x".repeat(95);
        List<String> wide = List.of("a".repeat(250), "b".repeat(250), "c".repeat(250), "d".repeat(250));
        String goodSwitch = switchName();
        uids.add(tooLong);

        for (String[] call : new String[][] {
            {body("Not A Service", List.of(routeOf(good, true)), List.of()), "service: "},
            {body(SERVICE, List.of(routeOf(good, true), routeOf(SERVICE + ".GET./x", true)), List.of()),
                "routes[1].flag: must start with route."},
            {body(SERVICE, List.of(routeOf(good, true)), List.of(switchOf("billing.x", List.of("a"), "a"))),
                "switches[0].name: must start with the service and a dot"},
            {body(SERVICE, List.of(routeOf(good, true), routeOf(tooLong, true)), List.of()),
                "routes[1].flag: longer than 100 characters"},
            {body(SERVICE, List.of(routeOf(good, true)), List.of(switchOf(goodSwitch, wide, "a".repeat(250)))),
                "switches[0].variants: longer than 1000 characters as stored"},
            {body(SERVICE, List.of(routeOf(good, true)), List.of(switchOf(goodSwitch, List.of("plain", "refund "), "plain"))),
                "switches[0].variants[1]: must not start or end with a space"},
            {body(SERVICE, List.of(routeOf(good, true)),
                List.of(switchOf(goodSwitch, List.of("plain", "<img src=x onerror=alert(1)>"), "plain"))),
                "switches[0].variants[1]: must not contain < > \" ' \\ & ` or a control character"}}) {
            HttpResponse<String> answer = register(call[0]);

            assertThat(answer.statusCode()).as(call[1]).isEqualTo(400);
            JsonNode error = json.readTree(answer.body()).get("error");
            assertThat(error.get("code").asString()).isEqualTo("FIELD_INVALID");
            assertThat(error.get("detail").asString()).contains(call[1]);
        }
        HttpResponse<String> unreadable = register("{\"service\": ");
        assertThat(unreadable.statusCode()).isEqualTo(400);
        assertThat(json.readTree(unreadable.body()).at("/error/code").asString()).isEqualTo("REQUEST_INVALID");

        assertThat(counts()).isEqualTo(before);
    }

    @Test
    @DisplayName("variants that fill FIXEDVALUES to exactly 1000 characters as ff4j stores them are 200; one more is 400 (Review Focus 2)")
    void fixedValuesAtTheColumnLimit() throws Exception {
        String fits = switchName();
        String over = switchName();
        Map<String, Long> before = counts();

        HttpResponse<String> refused = register(body(SERVICE, List.of(),
                List.of(switchOf(over, List.of("a".repeat(249), "b".repeat(249), "c".repeat(248), "d".repeat(249)),
                        "a".repeat(249)))));

        assertThat(refused.statusCode()).isEqualTo(400);
        assertThat(json.readTree(refused.body()).at("/error/detail").asString())
                .isEqualTo("switches[0].variants: longer than 1000 characters as stored");
        assertThat(counts()).isEqualTo(before);

        HttpResponse<String> accepted = register(body(SERVICE, List.of(),
                List.of(switchOf(fits, List.of("a".repeat(249), "b".repeat(249), "c".repeat(248), "d".repeat(248)),
                        "a".repeat(249)))));

        assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(200);
        assertThat(ownerJdbc().sql("SELECT length(fixedvalues) FROM flags.ff4j_properties WHERE property_id = :n")
                .param("n", fits).query(Integer.class).single()).isEqualTo(1000);
        assertThat(rawProperties.readProperty(fits).getFixedValues()).hasSize(4);
    }

    @Test
    @DisplayName("new variants that would overflow an existing switch's FIXEDVALUES are 400 naming the field, and the whole registration rolls back")
    void widenedVariantsOverTheColumnRollBack() throws Exception {
        String full = switchName();
        List<String> variants = List.of("a".repeat(249), "b".repeat(249), "c".repeat(248), "d".repeat(248));
        assertThat(register(body(SERVICE, List.of(), List.of(switchOf(full, variants, variants.get(0)))))
                .statusCode()).isEqualTo(200);
        String route = route();
        // The request's own variants fit; only with the switch's four do they overflow the column.
        List<String> widened = List.of("e");
        Map<String, Long> before = counts();
        Object lastRegistered = lastRegisteredAt(full);

        HttpResponse<String> answer = register(body(SERVICE, List.of(routeOf(route, true)),
                List.of(switchOf(full, widened, "e"))));

        assertThat(answer.statusCode()).isEqualTo(400);
        JsonNode error = json.readTree(answer.body()).get("error");
        assertThat(error.get("code").asString()).isEqualTo("FIELD_INVALID");
        assertThat(error.get("detail").asString())
                .isEqualTo("switches[0].variants: longer than 1000 characters as stored with the switch's own");
        assertThat(counts()).isEqualTo(before);
        assertThat(rawFeatures.exist(route)).as("the route in the same request is rolled back").isFalse();
        assertThat(rawProperties.readProperty(full).getFixedValues()).hasSize(4);
        assertThat(lastRegisteredAt(full)).isEqualTo(lastRegistered);
    }

    @Test
    @DisplayName("a body over 256 KB with its Content-Length is 413 REQUEST_TOO_LARGE")
    void bodyOver256KbIs413() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl() + REGISTRATIONS))
                .header("Authorization", "Bearer " + REGISTER_TOKEN)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(oversized()))
                .build();

        HttpResponse<String> answer = http.send(request, HttpResponse.BodyHandlers.ofString());

        assertThat(answer.statusCode()).isEqualTo(413);
        assertThat(json.readTree(answer.body()).at("/error/code").asString()).isEqualTo("REQUEST_TOO_LARGE");
    }

    @Test
    @DisplayName("a chunked body over 256 KB, with no Content-Length, is 413 too; without a token it is 401 (Review Focus 5)")
    void chunkedBodyOver256KbIs413() throws Exception {
        HttpResponse<String> answer = http.send(chunked("Bearer " + REGISTER_TOKEN), HttpResponse.BodyHandlers.ofString());

        assertThat(answer.statusCode()).isEqualTo(413);
        assertThat(json.readTree(answer.body()).at("/error/code").asString()).isEqualTo("REQUEST_TOO_LARGE");

        HttpResponse<String> anonymous = http.send(chunked(null), HttpResponse.BodyHandlers.ofString());
        assertThat(anonymous.statusCode()).as("the token is checked before the body is read").isEqualTo(401);
    }

    @Test
    @DisplayName("an unreleased route reads enable:false; once registered released it reads enable:true")
    void releaseShowsOnTheReadApi() throws Exception {
        String route = route();

        assertThat(register(body(SERVICE, List.of(routeOf(route, false)), List.of())).statusCode()).isEqualTo(200);
        assertThat(enabled(route)).isFalse();

        HttpResponse<String> released = register(body(SERVICE, List.of(routeOf(route, true)), List.of()));

        assertThat(result(released)).isEqualTo(Map.of("created", 0, "released", 1, "unchanged", 0));
        assertThat(enabled(route)).isTrue();
        assertThat(rows(route)).extracting(row -> row.get("action")).containsExactly("CREATE", "ENABLE");
        assertThat(rows(route).get(1)).containsEntry("actor", "registration:" + SERVICE);
    }

    @Test
    @DisplayName("enabling the service's group after a registration leaves its unreleased routes off")
    void groupEnableAfterRegistrationKeepsUnreleasedOff() throws Exception {
        String unreleased = route();
        String released = route();
        register(body(SERVICE, List.of(routeOf(unreleased, false), routeOf(released, true)), List.of()));
        featureStore.disable(released);

        featureStore.enableGroup(SERVICE);

        assertThat(enabled(unreleased)).isFalse();
        assertThat(enabled(released)).isTrue();
    }

    private String route() {
        String uid = "route.GET./api/v1/t7/" + UUID.randomUUID();
        uids.add(uid);
        return uid;
    }

    private String switchName() {
        String name = SERVICE + ".t7-" + UUID.randomUUID();
        uids.add(name);
        return name;
    }

    private static Map<String, Object> routeOf(String flag, boolean released) {
        Map<String, Object> route = new LinkedHashMap<>();
        route.put("flag", flag);
        route.put("released", released);
        return route;
    }

    private static Map<String, Object> switchOf(String name, List<String> variants, String defaultVariant) {
        Map<String, Object> switchJson = new LinkedHashMap<>();
        switchJson.put("name", name);
        switchJson.put("variants", variants);
        switchJson.put("default", defaultVariant);
        return switchJson;
    }

    private String body(String service, List<Map<String, Object>> routes, List<Map<String, Object>> switches) {
        return json.writeValueAsString(Map.of("service", service, "routes", routes, "switches", switches));
    }

    private HttpRequest request(String body) {
        return HttpRequest.newBuilder(URI.create(baseUrl() + REGISTRATIONS))
                .header("Authorization", "Bearer " + REGISTER_TOKEN)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
    }

    private HttpResponse<String> register(String body) throws IOException, InterruptedException {
        return http.send(request(body), HttpResponse.BodyHandlers.ofString());
    }

    private Map<String, Integer> result(HttpResponse<String> answer) {
        JsonNode node = json.readTree(answer.body());
        return Map.of("created", node.get("created").asInt(), "released", node.get("released").asInt(),
                "unchanged", node.get("unchanged").asInt());
    }

    /** A JSON body one byte over the limit: a valid start, then padding inside a string. */
    private static byte[] oversized() {
        String start = "{\"service\":\"" + SERVICE + "\",\"routes\":[],\"switches\":[],\"pad\":\"";
        String padding = "x".repeat(BodyLimitFilter.MAX_BYTES - start.length() - 1);
        return (start + padding + "\"}").getBytes(StandardCharsets.UTF_8);
    }

    /** The oversized body from a stream: the client sends it chunked, with no Content-Length. */
    private HttpRequest chunked(String authorization) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl() + REGISTRATIONS))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(oversized())));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return request.build();
    }

    /** The route's {@code enable} as the read API answers it to a service. */
    private boolean enabled(String route) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl() + "/ff4j/store/groups/" + SERVICE))
                .header("Authorization", "Bearer " + READ_TOKEN)
                .GET()
                .build();
        HttpResponse<String> answer = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(answer.statusCode()).isEqualTo(200);
        for (JsonNode feature : json.readTree(answer.body())) {
            if (route.equals(feature.get("uid").asString())) {
                return feature.get("enable").asBoolean();
            }
        }
        throw new AssertionError("the read API does not list " + route);
    }

    private Object lastRegisteredAt(String uid) {
        return ownerJdbc().sql("SELECT last_registered_at FROM flags.flag_registration WHERE uid = :u")
                .param("u", uid).query().singleValue();
    }

    private List<Map<String, Object>> rows(String target) {
        return ownerJdbc().sql("""
                SELECT actor, actor_type, action, target_type, target FROM flags.audit_event
                WHERE target = :t ORDER BY at, id
                """).param("t", target).query().listOfRows();
    }

    private Map<String, Long> counts() {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (String table : List.of("ff4j_features", "ff4j_properties", "audit_event", "flag_registration")) {
            counts.put(table, ownerJdbc().sql("SELECT count(*) FROM flags." + table).query(Long.class).single());
        }
        return counts;
    }
}
