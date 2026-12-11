package com.elioo.analytics.appointmentsperdoctorday.analytics;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * {@code analytics/sources.yaml} against the allowlist copies it names (P52, A§6a): every copy is at a version
 * the service accepts, matches the allowlist its source publishes when the build can reach it, and every
 * report reads only columns the copy holds. Each rule is proved both ways: the real file passes, and the
 * same data with one fault is named.
 */
@DisplayName("sources.yaml")
class SourcesTest {

    private static final String SOURCES = "analytics/sources.yaml";
    private static final String SOURCE = "appointment";
    private static final String REPORT = "appointments-per-doctor-day";

    @TempDir
    Path temp;

    @Test
    @DisplayName("every copy's version is one the service accepts")
    void everyCopyVersionIsAccepted() {
        assertThat(versionProblems(sources(), SourcesTest::classpathYaml)).isEmpty();

        Map<String, Object> sources = sources();
        source(sources).put("accepts", List.of(2));

        assertThat(versionProblems(sources, SourcesTest::classpathYaml)).containsExactly(SOURCE + " v1 is not accepted");
    }

    @Test
    @DisplayName("a copy is the allowlist its source publishes, when the build can reach it")
    void copyMatchesThePublishedAllowlist() throws IOException {
        assertThat(staleProblems(sources(), SourcesTest::classpathYaml)).as("published is empty: nothing to compare").isEmpty();

        Path same = temp.resolve("same.yaml");
        Files.writeString(same, "# the source's own file\n" + classpathText(String.valueOf(source(sources()).get("copy"))));
        Map<String, Object> published = sources();
        source(published).put("published", same.toString());
        assertThat(staleProblems(published, SourcesTest::classpathYaml)).as("same content, other formatting is no change").isEmpty();

        Path differing = temp.resolve("differing.yaml");
        Files.writeString(differing, "version: 1\ntables:\n  appointment:\n    columns: [id, reason]\n");
        source(published).put("published", differing.toString());
        assertThat(staleProblems(published, SourcesTest::classpathYaml))
                .singleElement().asString().contains("stale copy: run platform/analytics/pull-allowlist.sh");
    }

    @Test
    @DisplayName("a report reads only columns the copy holds")
    void reportReadsOnlyAcceptedColumns() {
        assertThat(readProblems(sources(), SourcesTest::classpathYaml)).isEmpty();

        Map<String, Object> sources = sources();
        reads(sources).add(SOURCE + ".appointment.reason");

        assertThat(readProblems(sources, SourcesTest::classpathYaml))
                .singleElement().asString().contains(SOURCE + ".appointment.reason").contains("not in the copy");
    }

    @Test
    @DisplayName("a report that reads an identifying column says so")
    void identifyingReadsAreSensitive() {
        assertThat(sensitivityProblems(sources(), SourcesTest::classpathYaml)).isEmpty();

        // The copy now lets doctor_id leave in clear for a stated reason, which makes it identifying.
        Function<String, Map<String, Object>> identifying = path -> {
            Map<String, Object> copy = classpathYaml(path);
            table(copy, "appointment").put("reason-identifying", new LinkedHashMap<>(Map.of("doctor_id", "the doctor is a public figure")));
            return copy;
        };
        assertThat(sensitivityProblems(sources(), identifying))
                .singleElement().asString().contains(REPORT).contains(SOURCE + ".appointment.doctor_id").contains("sensitive");

        Map<String, Object> marked = sources();
        report(marked).put("sensitive", true);
        assertThat(sensitivityProblems(marked, identifying)).isEmpty();
    }

    private static List<String> versionProblems(Map<String, Object> sources, Function<String, Map<String, Object>> copies) {
        List<String> problems = new ArrayList<>();
        sourcesOf(sources).forEach((name, body) -> {
            Map<String, Object> copy = copies.apply(String.valueOf(map(body).get("copy")));
            Object version = copy.get("version");
            if (!list(map(body).get("accepts")).contains(version)) {
                problems.add(name + " v" + version + " is not accepted");
            }
        });
        return problems;
    }

    private static List<String> staleProblems(Map<String, Object> sources, Function<String, Map<String, Object>> copies) {
        List<String> problems = new ArrayList<>();
        sourcesOf(sources).forEach((name, body) -> {
            String published = String.valueOf(map(body).getOrDefault("published", "")).strip();
            if (published.isEmpty() || "null".equals(published)) {
                return;
            }
            Map<String, Object> copy = copies.apply(String.valueOf(map(body).get("copy")));
            if (!copy.equals(fileYaml(Path.of(published)))) {
                problems.add(name + ": stale copy: run platform/analytics/pull-allowlist.sh");
            }
        });
        return problems;
    }

    private static List<String> readProblems(Map<String, Object> sources, Function<String, Map<String, Object>> copies) {
        List<String> problems = new ArrayList<>();
        reportsOf(sources).forEach((report, body) -> list(map(body).get("reads")).forEach(read -> {
            Read parsed = Read.of(String.valueOf(read));
            Object source = sourcesOf(sources).get(parsed.source());
            Map<String, Object> table = source == null ? Map.of()
                    : tables(copies.apply(String.valueOf(map(source).get("copy")))).getOrDefault(parsed.table(), Map.of());
            if (!list(map(table).get("columns")).contains(parsed.column())) {
                problems.add(report + " reads " + read + ", which is not in the copy");
            }
        }));
        return problems;
    }

    private static List<String> sensitivityProblems(Map<String, Object> sources, Function<String, Map<String, Object>> copies) {
        List<String> problems = new ArrayList<>();
        reportsOf(sources).forEach((report, body) -> list(map(body).get("reads")).forEach(read -> {
            Read parsed = Read.of(String.valueOf(read));
            Object source = sourcesOf(sources).get(parsed.source());
            if (source == null || Boolean.TRUE.equals(map(body).get("sensitive"))) {
                return;
            }
            Map<String, Object> table = tables(copies.apply(String.valueOf(map(source).get("copy")))).getOrDefault(parsed.table(), Map.of());
            if (map(table.get("reason-identifying")).containsKey(parsed.column())) {
                problems.add(report + " reads " + read + ", an identifying column: mark the report sensitive: true");
            }
        }));
        return problems;
    }

    /** {@code <source>.<table>.<column>}. */
    private record Read(String source, String table, String column) {
        static Read of(String text) {
            String[] parts = text.split("\\.");
            return parts.length == 3 ? new Read(parts[0], parts[1], parts[2]) : new Read(text, "", "");
        }
    }

    private static Map<String, Object> sources() {
        return classpathYaml(SOURCES);
    }

    private static Map<String, Object> sourcesOf(Map<String, Object> sources) {
        return map(sources.get("sources"));
    }

    private static Map<String, Object> reportsOf(Map<String, Object> sources) {
        return map(sources.get("reports"));
    }

    private static Map<String, Object> source(Map<String, Object> sources) {
        return map(sourcesOf(sources).get(SOURCE));
    }

    private static Map<String, Object> report(Map<String, Object> sources) {
        return map(reportsOf(sources).get(REPORT));
    }

    private static List<Object> reads(Map<String, Object> sources) {
        return list(report(sources).get("reads"));
    }

    private static Map<String, Map<String, Object>> tables(Map<String, Object> copy) {
        Map<String, Map<String, Object>> tables = new LinkedHashMap<>();
        map(copy.get("tables")).forEach((name, body) -> tables.put(name, map(body)));
        return tables;
    }

    private static Map<String, Object> table(Map<String, Object> copy, String name) {
        return map(map(copy.get("tables")).get(name));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object value) {
        return value instanceof List<?> l ? (List<Object>) l : List.of();
    }

    private static Map<String, Object> classpathYaml(String path) {
        return parse(classpathText(path));
    }

    private static Map<String, Object> fileYaml(Path path) {
        try {
            return parse(Files.readString(path));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + path, e);
        }
    }

    private static Map<String, Object> parse(String text) {
        return map(new Yaml(new SafeConstructor(new LoaderOptions())).load(text));
    }

    private static String classpathText(String path) {
        try (InputStream in = SourcesTest.class.getClassLoader().getResourceAsStream(path)) {
            assertThat(in).as(path + " is on the classpath").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + path, e);
        }
    }
}
