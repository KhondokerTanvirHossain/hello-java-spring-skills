package com.elioo.flags.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The token chains (§6): 401 without a valid token, 404 for what a valid token may not do, no session. */
@DisplayName("Token security chains")
class SecurityChainsIntegrationTest extends AbstractFlagsServerTest {

    private static final String GROUP_PATH = "/ff4j/store/groups/nothing-here";
    private static final String REGISTRATIONS = "/flags/registrations";

    private final HttpClient http = HttpClient.newHttpClient();

    @Autowired
    private JsonMapper json;

    @Test
    @DisplayName("a read with no header, a wrong token, the register token or another scheme is 401 AUTH_REQUIRED")
    void readWithoutOrWithAWrongTokenIs401() throws Exception {
        for (String authorization : new String[] {null, "Bearer wrong-token-wrong-token-wrong-token-xx",
                "Bearer " + REGISTER_TOKEN, "Basic " + READ_TOKEN, READ_TOKEN}) {
            HttpResponse<String> answer = send("GET", GROUP_PATH, authorization);

            assertThat(answer.statusCode()).as("Authorization: %s", authorization == null ? "none" : "sent").isEqualTo(401);
            assertThat(answer.headers().firstValue("WWW-Authenticate")).contains("Bearer");
            assertThat(json.readTree(answer.body()).at("/error/code").asString()).isEqualTo("AUTH_REQUIRED");
        }
    }

    @Test
    @DisplayName("an unknown path under /ff4j without a token is 401, not 404: nothing tells paths apart")
    void unknownPathWithoutATokenIs401() throws Exception {
        assertThat(send("GET", "/ff4j/store/features", null).statusCode()).isEqualTo(401);
    }

    @Test
    @DisplayName("both read tokens pass during a rotation")
    void secondReadTokenWorks() throws Exception {
        // The group is empty: a token that passes reaches the controller, whose answer is 404 NOT_FOUND.
        for (String token : List.of(READ_TOKEN, READ_TOKEN_2)) {
            HttpResponse<String> answer = send("GET", GROUP_PATH, "Bearer " + token);

            assertThat(answer.statusCode()).isEqualTo(404);
            assertThat(json.readTree(answer.body()).at("/error/code").asString()).isEqualTo("NOT_FOUND");
        }
    }

    @Test
    @DisplayName("the registration path refuses the read token and no token with 401")
    void registrationPathRefusesTheReadTokenAndNoToken() throws Exception {
        for (String authorization : new String[] {null, "Bearer " + READ_TOKEN, "Bearer " + READ_TOKEN_2}) {
            HttpResponse<String> answer = send("POST", REGISTRATIONS, authorization);

            assertThat(answer.statusCode()).isEqualTo(401);
            assertThat(json.readTree(answer.body()).at("/error/code").asString()).isEqualTo("AUTH_REQUIRED");
        }
    }

    @Test
    @DisplayName("a method other than POST on the registration path is 404 with the register token")
    void registrationPathAllowsOnlyPost() throws Exception {
        assertThat(send("GET", REGISTRATIONS, "Bearer " + REGISTER_TOKEN).statusCode()).isEqualTo(404);
        assertThat(send("DELETE", REGISTRATIONS, "Bearer " + REGISTER_TOKEN).statusCode()).isEqualTo(404);
    }

    @Test
    @DisplayName("no token reaches a log line, whether it passed or failed")
    void tokensNeverReachALogLine() throws Exception {
        Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        root.addAppender(captured);
        String wrong = "Bearer wrong-token-wrong-token-wrong-token-xx";
        try {
            for (String authorization : new String[] {"Bearer " + READ_TOKEN, "Bearer " + READ_TOKEN_2,
                    "Bearer " + REGISTER_TOKEN, wrong}) {
                send("GET", GROUP_PATH, authorization);
                send("GET", "/ff4j/store/features", authorization);
                send("POST", REGISTRATIONS, authorization);
            }
        } finally {
            root.detachAppender(captured);
        }

        List<String> lines = new ArrayList<>();
        for (ILoggingEvent event : new ArrayList<>(captured.list)) {
            lines.add(event.getFormattedMessage() + " " + event.getMDCPropertyMap() + " " + event.getThrowableProxy());
        }
        assertThat(lines).isNotEmpty();
        for (String token : List.of(READ_TOKEN, READ_TOKEN_2, REGISTER_TOKEN, wrong.substring("Bearer ".length()))) {
            assertThat(lines).noneMatch(line -> line.contains(token.substring(8)));
        }
    }

    @Test
    @DisplayName("the token chains never set a session cookie")
    void tokenChainsSetNoSessionCookie() throws Exception {
        for (String[] call : new String[][] {{"GET", GROUP_PATH, "Bearer " + READ_TOKEN},
                {"GET", GROUP_PATH, null}, {"POST", REGISTRATIONS, "Bearer " + REGISTER_TOKEN},
                {"GET", "/ff4j/store/features", "Bearer " + READ_TOKEN}}) {
            HttpResponse<String> answer = send(call[0], call[1], call[2]);

            assertThat(answer.headers().allValues("Set-Cookie")).as("%s %s", call[0], call[1]).isEmpty();
        }
    }

    @Test
    @DisplayName("health is open without a token and reports the database")
    void healthIsOpenAndUp() throws Exception {
        HttpResponse<String> answer = send("GET", "/actuator/health", null);

        assertThat(answer.statusCode()).isEqualTo(200);
        JsonNode health = json.readTree(answer.body());
        assertThat(health.get("status").asString()).isEqualTo("UP");
        assertThat(health.at("/components/db/status").asString()).isEqualTo("UP");
    }

    private HttpResponse<String> send(String method, String path, String authorization) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl() + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
