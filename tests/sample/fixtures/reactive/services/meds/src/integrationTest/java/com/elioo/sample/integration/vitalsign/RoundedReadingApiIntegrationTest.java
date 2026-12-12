package com.elioo.sample.integration.vitalsign;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.ff4j.core.Feature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import com.elioo.sample.core.flags.FlagDocument;
import com.elioo.sample.core.flags.FlagEngine;
import com.elioo.sample.integration.AbstractIntegrationTest;
import com.elioo.sample.integration.security.TestJwts;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The sample's feature-flag proof (GUIDE §15): an unreleased endpoint ({@code @Unreleased}, or the
 * route attribute in functional mode) answers like a missing route until its flag is on, and then
 * rounds through the {@code meds.reading.rounding} switch, half-up by default. Flags are set by
 * replacing the context's {@link FlagEngine} snapshot. The reading travels in the body, never in the
 * URL (P33).
 */
@DisplayName("Rounded reading API: an unreleased endpoint behind a switch")
class RoundedReadingApiIntegrationTest extends AbstractIntegrationTest {

    private static final String URI = "/api/v1/meds/patient/rounded-readings";
    private static final String MISSING = "/api/v1/meds/patient/no-such-readings";
    private static final String ROUTE_FLAG = "route.POST." + URI;
    private static final String SWITCH_FLAG = "meds.reading.rounding";
    private static final String READING = """
            { "value": 72.45 }
            """;
    private static final String ROLE = "PATIENT";
    private static final String IDENTITY = "user-a";
    private static final JsonMapper JSON = new JsonMapper();

    @Autowired
    private FlagEngine flagEngine;

    @AfterEach
    void noFlags() {
        flagEngine.replace(FlagDocument.empty());
    }

    /** The route's flag on, and the switch set to {@code rounding} unless it is null. */
    private void released(String rounding) {
        flagEngine.replace(new FlagDocument(Map.of(ROUTE_FLAG, new Feature(ROUTE_FLAG, true)),
                rounding == null ? Map.of() : Map.of(SWITCH_FLAG, rounding)));
    }

    private EntityExchangeResult<String> post(String uri, String body) {
        return webTestClient.post().uri(uri)
                .headers(headers -> headers.setBearerAuth(TestJwts.token(IDENTITY, ROLE)))
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .exchange()
                .expectBody(String.class)
                .returnResult();
    }

    private static JsonNode body(EntityExchangeResult<String> result) {
        return JSON.readTree(result.getResponseBody());
    }

    @Test
    @DisplayName("no flag: 404 HTTP_404, the same answer as a route that does not exist")
    void unreleasedIsMissing() {
        EntityExchangeResult<String> unreleased = post(URI, READING);
        EntityExchangeResult<String> missing = post(MISSING, READING);

        assertThat(unreleased.getStatus().value()).isEqualTo(404);
        assertThat(missing.getStatus().value()).isEqualTo(404);
        assertThat(body(unreleased).path("error").path("code").asString()).isEqualTo("HTTP_404");
        assertThat(body(unreleased).path("error").path("title").asString())
                .isEqualTo(body(missing).path("error").path("title").asString());
        assertThat(body(unreleased).path("error").path("detail").asString())
                .isEqualTo(body(missing).path("error").path("detail").asString());
    }

    @Test
    @DisplayName("released, no switch flag: 200, rounded half up (the default variant)")
    void releasedRoundsHalfUpByDefault() {
        released(null);

        EntityExchangeResult<String> result = post(URI, READING);

        assertThat(result.getStatus().value()).isEqualTo(200);
        assertThat(body(result).path("data").path("value").decimalValue()).isEqualByComparingTo("72.5");
    }

    @Test
    @DisplayName("released, meds.reading.rounding=floor: 200, rounded down")
    void releasedRoundsDownWithFloor() {
        released("floor");

        EntityExchangeResult<String> result = post(URI, READING);

        assertThat(result.getStatus().value()).isEqualTo(200);
        assertThat(body(result).path("data").path("value").decimalValue()).isEqualByComparingTo("72.4");
    }

    @Test
    @DisplayName("released, no value in the body: 400 FIELD_INVALID")
    void releasedRefusesAMissingValue() {
        released(null);

        EntityExchangeResult<String> result = post(URI, "{}");

        assertThat(result.getStatus().value()).isEqualTo(400);
        assertThat(body(result).path("error").path("code").asString()).isEqualTo("FIELD_INVALID");
    }

    @Test
    @DisplayName("its flag off: still unreleased, 404 HTTP_404 (503 is only for a released route)")
    void flagOffIsStillMissing() {
        flagEngine.replace(new FlagDocument(Map.of(ROUTE_FLAG, new Feature(ROUTE_FLAG, false)), Map.of()));

        EntityExchangeResult<String> result = post(URI, READING);

        assertThat(result.getStatus().value()).isEqualTo(404);
        assertThat(body(result).path("error").path("code").asString()).isEqualTo("HTTP_404");
    }
}
