package com.elioo.audit.console;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oidcLogin;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;

import com.elioo.audit.AuditApplication;
import com.elioo.audit.AuditDatabase;
import com.elioo.audit.ingest.IncomingAuditEvent;
import com.elioo.audit.store.AuditEventStore;
import com.elioo.audit.store.QuarantineStore;
import com.elioo.audit.store.QuarantinedRecord;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The console's pages as the service runs them (GUIDE §17): the real entry point, the real chain, the real
 * database; MockMvc with {@code oidcLogin()} stands in for the browser and the identity provider.
 */
@DisplayName("Console pages")
class ConsolePagesIntegrationTest {

    private static final SimpleGrantedAuthority AUDITOR = new SimpleGrantedAuthority("ROLE_AUDITOR");
    private static final String STREAM = "console-pages:0";
    private static final String TRACE_TEMPLATE = "https://traces.example/t/{traceId}";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static ConfigurableApplicationContext context;
    private static MockMvc mvc;
    private static AuditEventStore store;
    private static Path digests;

    @BeforeAll
    static void startConsole() throws IOException {
        digests = Files.createTempDirectory("console-pages-digests");
        context = AuditApplication.start(args("--elioo.audit.trace-url-template=" + TRACE_TEMPLATE));
        mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) context).apply(springSecurity()).build();
        store = context.getBean(AuditEventStore.class);
    }

    @AfterAll
    static void stopConsole() {
        context.close();
    }

    /** The service run's arguments, with a digest directory of this class's own: a digest written here is read only here. */
    private static String[] args(String... extra) {
        String[] own = AuditDatabase.runArgs(extra);
        List<String> all = new ArrayList<>();
        for (String arg : own) {
            if (!arg.startsWith("--AUDIT_DIGEST_DESTINATION=")) {
                all.add(arg);
            }
        }
        all.add("--AUDIT_DIGEST_DESTINATION=" + digests.toUri());
        all.add("--server.port=0");
        all.add("--server.address=127.0.0.1");
        all.add("--spring.security.oauth2.client.provider.keycloak.issuer-uri=http://idp.invalid/realms/main");
        all.add("--AUDIT_CONSOLE_CLIENT_SECRET=test-secret");
        all.add("--spring.security.oauth2.client.provider.keycloak.authorization-uri=http://idp.invalid/auth");
        all.add("--spring.security.oauth2.client.provider.keycloak.token-uri=http://idp.invalid/token");
        all.add("--spring.security.oauth2.client.provider.keycloak.jwk-set-uri=http://idp.invalid/certs");
        return all.toArray(String[]::new);
    }

    private static String newSubject() {
        return "auditor-" + UUID.randomUUID();
    }

    private static MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder request, String subject) {
        return request.with(oidcLogin().idToken(token -> token.subject(subject)).authorities(AUDITOR));
    }

    private static MockHttpServletRequestBuilder asPost(MockHttpServletRequestBuilder request, String subject) {
        return as(request.with(csrf()), subject);
    }

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }

    private static IncomingAuditEvent event(UUID subject, String entityType, UUID entityId, String actor,
            String traceId, JsonNode changes) {
        return new IncomingAuditEvent(UUID.randomUUID(), "appointment", "1.4.0", entityType, entityId, subject,
                "UPDATED", actor, "USER", List.of("patient"), Instant.now(), traceId, null, changes, "VIEW_RECORD");
    }

    private static String page(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private static MvcResult fetch(String path, String subject, String... params) throws Exception {
        MockHttpServletRequestBuilder request = get(path);
        for (int i = 0; i < params.length; i += 2) {
            request.param(params[i], params[i + 1]);
        }
        return mvc.perform(as(request, subject)).andReturn();
    }

    /** The console stream's rows for one auditor: {@code action|subject_id|query} (the row's query.after as JSON). */
    private static List<String> rowsOf(String actor) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Connection connection = AuditDatabase.asRuntime();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT action, subject_id, changes #>> '{query,after}' FROM audit.audit_event"
                                + " WHERE stream = 'console' AND actor = ? ORDER BY seq")) {
            statement.setString(1, actor);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    rows.add(result.getString(1) + "|" + result.getString(2) + "|" + result.getString(3));
                }
            }
        }
        return rows;
    }

    private static void asSuperuser(String... statements) throws SQLException {
        try (Connection connection = AuditDatabase.asSuperuser(); Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        }
    }

    @Test
    @DisplayName("search by subject shows who, when, what and the before and after of every change")
    void searchBySubjectShowsDiff() throws Exception {
        UUID subject = UUID.randomUUID();
        store.append(STREAM, event(subject, "Booking", UUID.randomUUID(), "user-diff", "trace-diff",
                json("{\"status\":{\"before\":\"REQUESTED\",\"after\":\"CONFIRMED\"},"
                        + "\"note\":{\"before\":null,\"after\":\"<script>alert(1)</script>\"}}")));

        MvcResult result = fetch("/audit", newSubject(), "subjectId", subject.toString());

        String html = page(result);
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(html).contains("<td>status</td>").contains("<td>REQUESTED</td>").contains("<td>CONFIRMED</td>")
                .contains("user-diff").contains("UPDATED").contains("VIEW_RECORD").contains("appointment");
        assertThat(html).as("values are escaped, never markup").doesNotContain("<script>alert(1)")
                .contains("&lt;script&gt;alert(1)&lt;/script&gt;");
        assertThat(html).as("a page of the console holds no inline script or style")
                .doesNotContainPattern("(?i)<script|<style|\\sstyle=|\\sonclick=");
        assertThat(mvc.perform(as(get("/"), newSubject())).andReturn().getResponse().getRedirectedUrl())
                .isEqualTo("/audit");
    }

    @Test
    @DisplayName("search by entity, actor and trace narrows the rows; the trace links to the tracing backend")
    void searchByEntityActorTrace() throws Exception {
        UUID entity = UUID.randomUUID();
        String actor = "actor-" + UUID.randomUUID();
        String trace = "trace-" + UUID.randomUUID().toString().replace("-", "");
        store.append(STREAM, event(null, "Prescription", entity, actor, trace, json("{}")));
        store.append(STREAM, event(null, "Prescription", UUID.randomUUID(), "other-" + actor, trace, json("{}")));
        String auditor = newSubject();

        String byEntity = page(fetch("/audit", auditor, "entityType", "Prescription", "entityId", entity.toString()));
        String byActor = page(fetch("/audit", auditor, "actor", actor));
        String byTrace = page(fetch("/audit", auditor, "traceId", trace));

        assertThat(byEntity).contains(actor).doesNotContain("other-" + actor);
        assertThat(byActor).contains(actor).doesNotContain("other-" + actor);
        assertThat(byTrace).contains(actor).contains("other-" + actor)
                .contains("href=\"https://traces.example/t/" + trace + "\"");
    }

    @Test
    @DisplayName("a refused field is a 400 page naming the field, and runs no query")
    void badFieldIsRefused() throws Exception {
        String auditor = newSubject();

        MvcResult result = fetch("/audit", auditor, "subjectId", "not-secret-a-uuid");

        assertThat(result.getResponse().getStatus()).isEqualTo(400);
        assertThat(page(result)).contains("Invalid fields: subjectId").doesNotContain("Invalid fields: subjectId, not-secret");
        assertThat(rowsOf(auditor)).isEmpty();
    }

    @Test
    @DisplayName("each search and each export is a console row with the query and the subject")
    void searchesAndExportsAreAudited() throws Exception {
        UUID subject = UUID.randomUUID();
        store.append(STREAM, event(subject, "Booking", UUID.randomUUID(), "user-a", null, json("{}")));
        String auditor = newSubject();

        fetch("/audit", auditor, "subjectId", subject.toString());
        MvcResult export = fetch("/audit/export.csv", auditor, "subjectId", subject.toString());
        mvc.perform(asyncDispatch(export));

        List<String> rows = rowsOf(auditor);
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).startsWith("SEARCH|" + subject + "|").contains("\"subjectId\": \"" + subject + "\"");
        assertThat(rows.get(1)).startsWith("EXPORT|" + subject + "|").contains("\"subjectId\": \"" + subject + "\"");
    }

    @Test
    @DisplayName("the export's permit release is registered for async requests, so an export that never starts gives it back")
    void exportPermitInterceptorIsRegistered() {
        Object interceptors = ReflectionTestUtils.getField(
                context.getBean(RequestMappingHandlerAdapter.class), "callableInterceptors");

        assertThat((Object[]) interceptors).extracting(interceptor -> interceptor.getClass().getSimpleName())
                .contains("ExportPermitInterceptor");
    }

    @Test
    @DisplayName("the export is a CSV of one header row, one column row and one row per event (its own row too), streamed")
    void exportStreamsOneRowPerEvent() throws Exception {
        UUID subject = UUID.randomUUID();
        for (int i = 0; i < 3; i++) {
            store.append(STREAM, event(subject, "Booking", UUID.randomUUID(), "user-csv-" + i, null,
                    json("{\"reason\":{\"before\":null,\"after\":\"=HYPERLINK(\\\"http://x\\\")\"}}")));
        }

        MvcResult started = fetch("/audit/export.csv", newSubject(), "subjectId", subject.toString());
        assertThat(started.getRequest().isAsyncStarted()).isTrue();
        MockHttpServletResponse response = mvc.perform(asyncDispatch(started)).andReturn().getResponse();

        assertThat(MediaType.parseMediaType(response.getContentType()))
                .isEqualTo(new MediaType("text", "csv", StandardCharsets.UTF_8));
        assertThat(response.getHeader("Content-Disposition")).startsWith("attachment");
        String[] lines = response.getContentAsString(StandardCharsets.UTF_8).split("\r\n");
        // The export's own console row (EXPORT, about this subject) is written first, so the export holds it too.
        assertThat(lines).hasSize(6);
        assertThat(lines[0]).startsWith("# query: ").contains("subjectId=" + subject).contains("; exported at ");
        assertThat(lines[1]).isEqualTo(CsvExport.columnRow().strip());
        assertThat(lines[2]).contains("user-csv-0");
        assertThat(lines[4]).contains("user-csv-2").contains("reason: null → =HYPERLINK");
        assertThat(lines[5]).contains(",console,").contains(",EXPORT,").contains(",AUDITOR,");
    }

    @Test
    @DisplayName("when the self-audit row cannot be written, the answer is 503 and no result is returned")
    void searchFailsWhenSelfAuditCannotBeWritten() throws Exception {
        UUID subject = UUID.randomUUID();
        String actor = "must-not-leak-" + UUID.randomUUID();
        store.append(STREAM, event(subject, "Booking", UUID.randomUUID(), actor, null, json("{}")));
        String auditor = newSubject();
        asSuperuser("""
                CREATE FUNCTION audit.refuse_search() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'search rows refused'; END $$""",
                "CREATE TRIGGER refuse_search BEFORE INSERT ON audit.audit_event FOR EACH ROW"
                        + " WHEN (NEW.stream = 'console' AND NEW.action IN ('SEARCH', 'EXPORT'))"
                        + " EXECUTE FUNCTION audit.refuse_search()");
        try {
            MvcResult search = fetch("/audit", auditor, "subjectId", subject.toString());
            MvcResult export = fetch("/audit/export.csv", auditor, "subjectId", subject.toString());

            assertThat(search.getResponse().getStatus()).isEqualTo(503);
            assertThat(page(search)).contains("unavailable").doesNotContain(actor);
            assertThat(export.getResponse().getStatus()).isEqualTo(503);
            assertThat(export.getRequest().isAsyncStarted()).isFalse();
            assertThat(page(export)).doesNotContain(actor);
            assertThat(rowsOf(auditor)).isEmpty();
        } finally {
            asSuperuser("DROP TRIGGER refuse_search ON audit.audit_event", "DROP FUNCTION audit.refuse_search()");
        }
    }

    @Test
    @DisplayName("verify reports a stream intact, then broken once a row is edited, and says how long it took")
    void verifyPageReportsIntactAndBroken(TestReporter reporter) throws Exception {
        UUID entity = UUID.randomUUID();
        String stream = "console-pages-verify:" + Math.abs(entity.hashCode() % 1000);
        store.append(stream, event(null, "VerifyProbe", entity, "user-verify", null, json("{}")));
        store.append(stream, event(null, "VerifyProbe", entity, "user-verify", null, json("{}")));
        String auditor = newSubject();
        MockHttpServletRequestBuilder verify = post("/verify").param("entityType", "VerifyProbe")
                .param("entityId", entity.toString());

        String intact = page(mvc.perform(asPost(verify, auditor)).andReturn());

        assertThat(intact).contains("Result: INTACT").contains(stream).contains("Checked 2 rows in ");

        asSuperuser("UPDATE audit.audit_event SET actor = 'tampered' WHERE stream = '" + stream + "' AND seq = 1");
        try {
            String broken = page(mvc.perform(asPost(post("/verify").param("entityType", "VerifyProbe")
                    .param("entityId", entity.toString()), auditor)).andReturn());

            assertThat(broken).contains("Result: BROKEN").contains("HASH_MISMATCH").contains(stream);
        } finally {
            asSuperuser("UPDATE audit.audit_event SET actor = 'user-verify' WHERE stream = '" + stream
                    + "' AND seq = 1");
        }
        Matcher time = Pattern.compile("Checked (\\d+) rows in (\\d+) ms").matcher(intact);
        assertThat(time.find()).isTrue();
        reporter.publishEntry("verify of " + time.group(1) + " rows", time.group(2) + " ms");
    }

    @Test
    @DisplayName("verify of every stream names a stream removed with its tenant as removed by its command, never intact")
    void verifyPageNamesARemovedStream() throws Exception {
        UUID command = UUID.randomUUID();
        String stream = "pages-removed/appointment.audit.v1:0";
        asSuperuser("INSERT INTO audit.tenant_removal (tenant_id, stream, last_seq, last_hash, removed_at, command_id)"
                + " VALUES ('pages-removed', '" + stream + "', 4, '" + "d".repeat(64) + "',"
                + " timestamptz '2026-12-13 10:15:30.123456+00', '" + command + "')");
        try {
            String html = page(mvc.perform(asPost(post("/verify"), newSubject())).andReturn());

            Matcher row = Pattern.compile("<td>" + Pattern.quote(stream) + "</td>\\s*<td>0</td>\\s*<td>([^<]*)</td>")
                    .matcher(html);
            assertThat(row.find()).as(html).isTrue();
            assertThat(row.group(1)).isEqualTo("removed by command " + command + " at 2026-12-13T10:15:30.123456Z");
        } finally {
            asSuperuser("DELETE FROM audit.tenant_removal WHERE stream = '" + stream + "'");
        }
    }

    @Test
    @DisplayName("verify, of every stream or of one entity, is a console row before the result; an entity no row is"
            + " about is no rows found, not intact; half an entity is refused")
    void verifyIsAudited(TestReporter reporter) throws Exception {
        UUID entity = UUID.randomUUID();
        String auditor = newSubject();

        MvcResult all = mvc.perform(asPost(post("/verify"), auditor)).andReturn();
        MvcResult one = mvc.perform(asPost(post("/verify").param("entityType", "Booking")
                .param("entityId", entity.toString()), auditor)).andReturn();
        MvcResult half = mvc.perform(asPost(post("/verify").param("entityType", "Booking"), auditor)).andReturn();
        MvcResult form = fetch("/verify", auditor);

        assertThat(all.getResponse().getStatus()).isEqualTo(200);
        assertThat(page(all)).contains("Result: ");
        Matcher time = Pattern.compile("Checked (\\d+) rows in (\\d+) ms").matcher(page(all));
        assertThat(time.find()).isTrue();
        reporter.publishEntry("verify of every stream, " + time.group(1) + " rows", time.group(2) + " ms");
        assertThat(one.getResponse().getStatus()).isEqualTo(200);
        assertThat(page(one)).as("an entity no row is about").contains("Result: NO ROWS FOUND")
                .doesNotContain("Result: INTACT");
        assertThat(half.getResponse().getStatus()).isEqualTo(400);
        assertThat(form.getResponse().getStatus()).isEqualTo(200);
        List<String> rows = rowsOf(auditor);
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).startsWith("VERIFY|null|").contains("\"scope\": \"all\"");
        assertThat(rows.get(1)).startsWith("VERIFY|null|").contains("\"entityId\": \"" + entity + "\"");
    }

    @Test
    @DisplayName("the activity tab searches by user and by address, and links the trace")
    void activityTabSearchesByUserAndIp() throws Exception {
        String user = "user-" + UUID.randomUUID();
        String other = "user-" + UUID.randomUUID();
        insertActivity(user, "10.1.2.3", "/api/v1/booking/{id}", "trace-act-1");
        insertActivity(other, "10.9.9.9", "/api/v1/other-route", "trace-act-2");
        String auditor = newSubject();

        String byUser = page(fetch("/activity", auditor, "userId", user));
        String byIp = page(fetch("/activity", auditor, "clientIp", "10.9.9.9", "from", "2020-01-01"));
        MvcResult badIp = fetch("/activity", auditor, "clientIp", "10.9.9.9; drop");

        assertThat(byUser).contains(user).contains("/api/v1/booking/{id}").contains("10.1.2.3")
                .contains("href=\"https://traces.example/t/trace-act-1\"").doesNotContain(other);
        assertThat(byIp).contains(other).contains("/api/v1/other-route").doesNotContain(user);
        assertThat(badIp.getResponse().getStatus()).isEqualTo(400);
        List<String> rows = rowsOf(auditor);
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).startsWith("SEARCH|null|").contains("\"tab\": \"activity\"")
                .contains("\"userId\": \"" + user + "\"");
    }

    @Test
    @DisplayName("a digest is written, listed and downloaded, each a console row; a name that is no digest's is 404")
    void digestDownloadIsAudited() throws Exception {
        String auditor = newSubject();
        MvcResult written = mvc.perform(asPost(post("/digests"), auditor)).andReturn();
        if (written.getResponse().getStatus() == 409) {
            Thread.sleep(1100);
            written = mvc.perform(asPost(post("/digests"), auditor)).andReturn();
        }
        assertThat(written.getResponse().getStatus()).isEqualTo(302);
        assertThat(written.getResponse().getRedirectedUrl()).isEqualTo("/digests");

        String list = page(fetch("/digests", auditor));
        Matcher name = Pattern.compile("audit-heads-\\d{8}T\\d{6}Z\\.json").matcher(list);
        assertThat(name.find()).isTrue();
        MvcResult download = fetch("/digests/" + name.group(), auditor);
        MvcResult notADigest = fetch("/digests/passwd.json", auditor);

        assertThat(download.getResponse().getStatus()).isEqualTo(200);
        assertThat(download.getResponse().getContentType()).startsWith("application/json");
        assertThat(json(page(download)).get("signature").stringValue()).hasSize(64);
        assertThat(download.getResponse().getHeader("Content-Disposition")).contains(name.group());
        assertThat(notADigest.getResponse().getStatus()).isEqualTo(404);
        List<String> rows = rowsOf(auditor);
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).startsWith("DIGEST_WRITE|");
        assertThat(rows.get(1)).startsWith("DIGEST_DOWNLOAD|null|").contains("\"name\": \"" + name.group() + "\"");
    }

    @Test
    @DisplayName("the quarantine page shows the count and where each record came from, never a value")
    void quarantinePageShowsCountWithoutValues() throws Exception {
        QuarantineStore quarantine = context.getBean(QuarantineStore.class);
        quarantine.quarantine(new QuarantinedRecord("appointment.audit.v1", 2, 4711L,
                "KEY-SECRET".getBytes(StandardCharsets.UTF_8), "VALUE-SECRET".getBytes(StandardCharsets.UTF_8),
                List.of(new QuarantinedRecord.Header("h", "HEADER-SECRET".getBytes(StandardCharsets.UTF_8)))),
                IllegalArgumentException.class);

        MvcResult result = fetch("/quarantine", newSubject());

        String html = page(result);
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(html).contains("appointment.audit.v1").contains("<td>4711</td>")
                .contains("java.lang.IllegalArgumentException").contains("Records in quarantine: ")
                .doesNotContain("KEY-SECRET").doesNotContain("VALUE-SECRET").doesNotContain("HEADER-SECRET");
    }

    @Test
    @DisplayName("with the database down the console answers 503 unavailable, not a stack trace")
    void consoleAnswers503WhenDatabaseDown() throws Exception {
        asSuperuser("CREATE ROLE audit_down LOGIN PASSWORD 'audit_down_local' IN ROLE " + AuditDatabase.RUNTIME);
        String[] downArgs = Arrays.stream(args()).map(arg -> arg.startsWith("--AUDIT_DB_USER=")
                ? "--AUDIT_DB_USER=audit_down" : arg.startsWith("--AUDIT_DB_PASSWORD=")
                ? "--AUDIT_DB_PASSWORD=audit_down_local" : arg).toArray(String[]::new);
        try (ConfigurableApplicationContext down = AuditApplication.start(downArgs)) {
            MockMvc downMvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) down)
                    .apply(springSecurity()).build();
            asSuperuser("ALTER ROLE audit_down NOLOGIN",
                    "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = 'audit_down'");

            MvcResult search = downMvc.perform(as(get("/audit"), newSubject())).andReturn();
            MvcResult quarantine = downMvc.perform(as(get("/quarantine"), newSubject())).andReturn();

            assertThat(search.getResponse().getStatus()).isEqualTo(503);
            assertThat(page(search)).contains("unavailable").doesNotContain("Exception");
            assertThat(quarantine.getResponse().getStatus()).isEqualTo(503);
        } finally {
            asSuperuser("DROP ROLE IF EXISTS audit_down");
        }
    }

    private static void insertActivity(String user, String ip, String route, String trace) throws SQLException {
        try (Connection connection = AuditDatabase.asRuntime();
                PreparedStatement statement = connection.prepareStatement("""
                        INSERT INTO audit.activity_record (id, occurred_at, received_at, user_id, method, route, status,
                            duration_ms, trace_id, client_ip, app_version, platform, gateway_instance)
                        VALUES (?, ?, ?, ?, 'GET', ?, 200, 12, ?, ?::inet, '2.3.1', 'ios', 'gateway-0')""")) {
            statement.setObject(1, UUID.randomUUID());
            statement.setTimestamp(2, Timestamp.from(Instant.now()));
            statement.setTimestamp(3, Timestamp.from(Instant.now()));
            statement.setString(4, user);
            statement.setString(5, route);
            statement.setString(6, trace);
            statement.setString(7, ip);
            statement.executeUpdate();
        }
    }
}
