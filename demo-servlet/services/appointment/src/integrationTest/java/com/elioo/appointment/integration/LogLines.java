package com.elioo.appointment.integration;

import java.util.List;
import java.util.Optional;

import org.springframework.boot.test.system.CapturedOutput;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The service's log lines as a test captured them from stdout (GUIDE §7, accepted: P43): one JSON
 * object per line, and no log file to read. A test that reads logs annotates its class with
 * {@code @ExtendWith(OutputCaptureExtension.class)}, and its test methods take a {@link CapturedOutput}.
 */
public final class LogLines {

    private static final JsonMapper JSON = new JsonMapper();

    private LogLines() {
    }

    /** Every captured stdout line that parses as a JSON object, in order; other lines (banner, Gradle) skipped. */
    public static List<JsonNode> json(CapturedOutput output) {
        return output.getOut().lines()
                .filter(line -> line.startsWith("{"))
                .map(LogLines::parse)
                .flatMap(Optional::stream)
                .filter(JsonNode::isObject)
                .toList();
    }

    /** The JSON lines whose "Trace-Id" equals traceId. */
    public static List<JsonNode> withTraceId(CapturedOutput output, String traceId) {
        return json(output).stream().filter(line -> traceId.equals(line.path("Trace-Id").asString())).toList();
    }

    /** The JSON lines whose "message" equals message. */
    public static List<JsonNode> withMessage(CapturedOutput output, String message) {
        return json(output).stream().filter(line -> message.equals(line.path("message").asString())).toList();
    }

    /** A line cut short (still being written when the output was read) is not a log line yet. */
    private static Optional<JsonNode> parse(String line) {
        try {
            return Optional.of(JSON.readTree(line));
        } catch (JacksonException notJson) {
            return Optional.empty();
        }
    }
}
