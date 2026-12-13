package com.elioo.flags.kit.core.flags;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.ff4j.core.Feature;
import org.ff4j.core.FeatureStore;
import org.ff4j.property.PropertyInt;
import org.ff4j.property.PropertyString;
import org.ff4j.property.store.PropertyStore;
import org.ff4j.strategy.WhiteListStrategy;
import org.ff4j.strategy.el.ExpressionFlipStrategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;

import com.elioo.flags.integration.AbstractFlagsServerTest;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The contract (§5.2, §9): what the server answers is read back by the clients' own parser, the
 * kit's {@link FlagDocument}, copied here unchanged. The records mirror ff4j-webapi's JSON; this
 * test, not the records, decides whether they are right.
 */
@DisplayName("Read API contract with FlagDocument.parse")
class ReadContractIntegrationTest extends AbstractFlagsServerTest {

    private static final String GROUP = "meds";
    private static final String ROUTE = "route.GET./api/v1/meds/patient/readings";
    // Not "&": ff4j-core's MappingUtil joins and splits a strategy's parameters on '&', so the JDBC store
    // gives back "meds.beta " for "meds.beta & meds.dark" (a limit of ff4j 3.0.0, outside this contract).
    private static final String EXPRESSION = "meds.beta | meds.dark";
    private static final List<String> FEATURES = List.of(ROUTE, "meds.dark", "meds.beta", "meds.expr");
    /** A feature of another service's group, so a tenant override of it belongs to that service. */
    private static final String OTHER_FEATURE = "other.flag";
    private static final List<String> SEEDED_FEATURES = List.of(ROUTE, "meds.dark", "meds.beta", "meds.expr",
            OTHER_FEATURE);
    private static final List<String> OVERRIDES = List.of("tenant.acme.meds.dark", "tenant.acme." + ROUTE,
            "tenant.acme." + OTHER_FEATURE);
    private static final List<String> PROPERTIES = List.of("meds.appointment.cancellation", "other.x", "meds.page-size",
            "medsx.y", OVERRIDES.get(0), OVERRIDES.get(1), OVERRIDES.get(2));

    private final HttpClient http = HttpClient.newHttpClient();

    @Autowired
    private FeatureStore features;
    @Autowired
    private PropertyStore properties;
    @Autowired
    private JsonMapper json;

    @BeforeEach
    void seed() {
        cleanUp();
        features.create(new Feature(ROUTE, true, "route", GROUP));
        features.create(new Feature("meds.dark", false, "dark", GROUP, Set.of("DOCTOR")));
        Feature beta = new Feature("meds.beta", true, "beta", GROUP);
        beta.setFlippingStrategy(new WhiteListStrategy("u1"));
        features.create(beta);
        Feature expr = new Feature("meds.expr", true, "expr", GROUP);
        expr.setFlippingStrategy(new ExpressionFlipStrategy("meds.expr", EXPRESSION));
        features.create(expr);
        properties.createProperty(new PropertyString("meds.appointment.cancellation", "refund",
                Set.of("plain", "refund")));
        properties.createProperty(new PropertyString("other.x", "1"));
        properties.createProperty(new PropertyInt("meds.page-size", "20"));
        properties.createProperty(new PropertyString("medsx.y", "1"));
        features.create(new Feature(OTHER_FEATURE, true, "other", "other"));
        for (String override : OVERRIDES) {
            properties.createProperty(new PropertyString(override, "false", Set.of("false", "true")));
        }
    }

    @AfterEach
    void cleanUp() {
        for (String uid : SEEDED_FEATURES) {
            if (features.exist(uid)) {
                features.delete(uid);
            }
            ownerJdbc().sql("DELETE FROM flags.audit_event WHERE target = :t").param("t", uid).update();
            ownerJdbc().sql("DELETE FROM flags.flag_registration WHERE uid = :t").param("t", uid).update();
        }
        for (String name : PROPERTIES) {
            if (properties.existProperty(name)) {
                properties.deleteProperty(name);
            }
            ownerJdbc().sql("DELETE FROM flags.audit_event WHERE target = :t").param("t", name).update();
        }
    }

    @Test
    @DisplayName("the group answer parses into the seeded snapshot")
    void groupAnswerParsesIntoTheSameSnapshot() throws Exception {
        HttpResponse<String> answer = get("/ff4j/store/groups/" + GROUP);

        assertThat(answer.statusCode()).isEqualTo(200);
        FlagDocument document = FlagDocument.parse(answer.body(), "[]");
        assertThat(document.features()).containsOnlyKeys(FEATURES);
        assertThat(document.features().get("meds.dark").isEnable()).isFalse();
        assertThat(document.features().get("meds.dark").getPermissions()).containsExactly("DOCTOR");
        assertThat(document.features().get(ROUTE).isEnable()).isTrue();
        assertThat(document.features().get("meds.beta").getFlippingStrategy()).isInstanceOf(WhiteListStrategy.class);
        assertThat(document.features().get("meds.beta").getFlippingStrategy().getInitParams())
                .containsEntry("grantedClients", "u1");
        FlagDocument.DeferredStrategy expression =
                (FlagDocument.DeferredStrategy) document.features().get("meds.expr").getFlippingStrategy();
        assertThat(expression.className()).isEqualTo(ExpressionFlipStrategy.class.getName());
        assertThat(expression.getInitParams()).containsEntry("expression", EXPRESSION);
    }

    @Test
    @DisplayName("every field of ff4j's group shape is written, nulls included")
    void groupAnswerWritesEveryField() throws Exception {
        JsonNode route = element(get("/ff4j/store/groups/" + GROUP).body(), ROUTE);

        assertThat(route.propertyNames()).containsExactlyInAnyOrder("uid", "enable", "description", "group",
                "permissions", "flippingStrategy", "customProperties");
        assertThat(route.get("flippingStrategy").isNull()).isTrue();
    }

    @Test
    @DisplayName("the properties answer parses into strings, the int included")
    void propertiesAnswerParsesIntoTheSameSnapshot() throws Exception {
        HttpResponse<String> answer = get("/ff4j/propertyStore/properties");

        assertThat(answer.statusCode()).isEqualTo(200);
        FlagDocument document = FlagDocument.parse("[]", answer.body());
        assertThat(document.properties()).containsEntry("meds.appointment.cancellation", "refund")
                .containsEntry("other.x", "1").containsEntry("meds.page-size", "20");
        JsonNode cancellation = propertyNode(answer.body(), "meds.appointment.cancellation");
        assertThat(cancellation.get("fixedValues").valueStream().map(JsonNode::asString)).containsExactly("plain", "refund");
        assertThat(propertyNode(answer.body(), "meds.page-size").get("type").asString())
                .isEqualTo(PropertyInt.class.getName());
    }

    @Test
    @DisplayName("forService keeps only the service's own switches")
    void forServiceKeepsOnlyTheServicesSwitches() throws Exception {
        FlagDocument document = FlagDocument.forService(GROUP, get("/ff4j/store/groups/" + GROUP).body(),
                get("/ff4j/propertyStore/properties").body());

        assertThat(document.properties()).containsKeys("meds.appointment.cancellation", "meds.page-size")
                .doesNotContainKey("other.x");
    }

    @Test
    @DisplayName("with ?service=, exactly the share forService keeps of the whole store: the switches and the features' tenant overrides")
    void serviceFilterAnswersOnlyTheServicesShare() throws Exception {
        HttpResponse<String> answer = get("/ff4j/propertyStore/properties?service=" + GROUP);

        assertThat(answer.statusCode()).isEqualTo(200);
        assertThat(FlagDocument.parse("[]", answer.body()).properties().keySet())
                .as("exactly the share the client keeps of the whole store, no more and no less")
                .isEqualTo(clientShare(GROUP))
                .contains("meds.appointment.cancellation", "meds.page-size", "tenant.acme.meds.dark",
                        "tenant.acme." + ROUTE)
                .doesNotContain("other.x", "medsx.y", "tenant.acme." + OTHER_FEATURE);
        JsonNode cancellation = propertyNode(answer.body(), "meds.appointment.cancellation");
        assertThat(cancellation.get("fixedValues").valueStream().map(JsonNode::asString)).containsExactly("plain", "refund");
        assertThat(propertyNode(answer.body(), "meds.page-size").get("type").asString())
                .isEqualTo(PropertyInt.class.getName());
    }

    @Test
    @DisplayName("another service's ?service= answers its own share, none of meds'")
    void serviceFilterAnswersAnotherServicesShare() throws Exception {
        HttpResponse<String> answer = get("/ff4j/propertyStore/properties?service=other");

        assertThat(answer.statusCode()).isEqualTo(200);
        assertThat(FlagDocument.parse("[]", answer.body()).properties().keySet())
                .isEqualTo(clientShare("other"))
                .contains("other.x", "tenant.acme." + OTHER_FEATURE)
                .doesNotContain("meds.page-size", "tenant.acme.meds.dark");
    }

    @Test
    @DisplayName("without ?service=, or with a blank one, every property, another service's and its tenants' included, as before")
    void noServiceFilterAnswersEveryProperty() throws Exception {
        for (String path : List.of("/ff4j/propertyStore/properties", "/ff4j/propertyStore/properties?service=",
                "/ff4j/propertyStore/properties?service=%20")) {
            HttpResponse<String> answer = get(path);

            assertThat(answer.statusCode()).as(path).isEqualTo(200);
            assertThat(FlagDocument.parse("[]", answer.body()).properties()).as(path)
                    .containsKeys(PROPERTIES.toArray(String[]::new));
        }
    }

    /** What the kit keeps for {@code service} of the whole, unfiltered store. */
    private Set<String> clientShare(String service) throws Exception {
        String group = get("/ff4j/store/groups/" + service).body();
        return FlagDocument.forService(service, group, get("/ff4j/propertyStore/properties").body()).properties()
                .keySet();
    }

    @ParameterizedTest(name = "group {0}")
    @CsvSource({"nothing", "MEDS"})
    @DisplayName("an unknown group is 404 in the envelope")
    void emptyOrUnknownGroupIs404(String group) throws Exception {
        HttpResponse<String> answer = get("/ff4j/store/groups/" + group);

        assertThat(answer.statusCode()).isEqualTo(404);
        assertThat(json.readTree(answer.body()).at("/error/code").asString()).isEqualTo("NOT_FOUND");
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({"GET,/ff4j/store/features", "POST,/ff4j/store/clear", "POST,/ff4j/store/groups/meds",
            "PUT,/ff4j/propertyStore/properties", "DELETE,/ff4j/store/groups/meds", "GET,/ff4j/store/groups/meds/x"})
    @DisplayName("any other path under /ff4j with a token is 404 and the store is unchanged")
    void otherPathsUnderFf4jAre404WithAToken(String method, String path) throws Exception {
        Map<String, Feature> before = features.readAll();
        int propertyCount = properties.readAllProperties().size();

        HttpResponse<String> answer = http.send(HttpRequest.newBuilder(URI.create(baseUrl() + path))
                .header("Authorization", "Bearer " + READ_TOKEN)
                .method(method, HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());

        assertThat(answer.statusCode()).isEqualTo(404);
        assertThat(features.readAll()).containsOnlyKeys(before.keySet());
        assertThat(properties.readAllProperties()).hasSize(propertyCount);
        assertThat(features.readGroup(GROUP)).containsOnlyKeys(FEATURES);
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create(baseUrl() + path))
                .header("Authorization", "Bearer " + READ_TOKEN).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode element(String body, String uid) {
        return json.readTree(body).valueStream().filter(node -> uid.equals(node.get("uid").asString())).findFirst()
                .orElseThrow();
    }

    private JsonNode propertyNode(String body, String name) {
        return json.readTree(body).valueStream().filter(node -> name.equals(node.get("name").asString())).findFirst()
                .orElseThrow();
    }
}
