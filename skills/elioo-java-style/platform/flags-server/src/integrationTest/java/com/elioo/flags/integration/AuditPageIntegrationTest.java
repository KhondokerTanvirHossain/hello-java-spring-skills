package com.elioo.flags.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Audit page")
class AuditPageIntegrationTest extends AbstractFlagsServerTest {

    private ConsoleSession session;
    private final String tag = "t8a" + UUID.randomUUID().toString().replace("-", "");

    @AfterEach
    void cleanUp() {
        ownerJdbc().sql("DELETE FROM flags.audit_event WHERE target LIKE :p").param("p", tag + "%").update();
    }

    private void row(String target, String actor, String at, String description) {
        ownerJdbc().sql("""
                INSERT INTO flags.audit_event (id, at, actor, actor_type, action, target_type, target, before, after)
                VALUES (:id, CAST(:at AS timestamptz), :actor, 'USER', 'UPDATE', 'FEATURE', :target, NULL,
                        CAST(:after AS jsonb))""")
                .param("id", UUID.randomUUID())
                .param("at", at)
                .param("actor", actor)
                .param("target", target)
                .param("after", "{\"description\":\"" + description + "\"}")
                .update();
    }

    private static String q(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /** The admin's password change happens once per test, so every request of a test shares one session. */
    private ConsoleSession session() {
        if (session == null) {
            session = signInAsAdmin();
        }
        return session;
    }

    private String page(String query) {
        HttpResponse<String> answer = session().get("/audit" + query);
        assertThat(answer.statusCode()).isEqualTo(200);
        return answer.body();
    }

    @Test
    @DisplayName("the newest row comes first")
    void newestFirst() {
        row(tag + "-old", "alice", "2026-01-01T10:00:00Z", "d");
        row(tag + "-new", "alice", "2026-01-02T10:00:00Z", "d");

        String body = page("?target=" + q(tag));

        assertThat(body.indexOf(tag + "-new")).isPositive().isLessThan(body.indexOf(tag + "-old"));
    }

    @Test
    @DisplayName("target contains, actor exact, dates UTC inclusive")
    void filtersByTargetActorAndDate() {
        row(tag + "-a", "alice", "2026-01-01T00:00:00Z", "d");
        row(tag + "-b", "alice", "2026-01-02T23:59:59Z", "d");
        row(tag + "-c", "bob", "2026-01-02T12:00:00Z", "d");
        row(tag + "-d", "alice", "2026-01-03T00:00:00Z", "d");

        String body = page("?target=" + q(tag) + "&actor=alice&from=2026-01-01&to=2026-01-02");

        assertThat(body).contains(tag + "-a", tag + "-b").doesNotContain(tag + "-c").doesNotContain(tag + "-d");
        // The actor is an exact match: a prefix of alice finds none of alice's rows, and bob's are not alice's.
        assertThat(page("?target=" + q(tag) + "&actor=ali")).doesNotContain(tag + "-a").doesNotContain(tag + "-b");
        assertThat(page("?target=" + q(tag) + "&actor=alice")).contains(tag + "-a", tag + "-b", tag + "-d")
                .doesNotContain(tag + "-c");
    }

    @Test
    @DisplayName("percent and underscore in the target filter match themselves only")
    void targetFilterTreatsPercentAndUnderscoreLiterally() {
        row(tag + "-100%-done", "alice", "2026-01-01T10:00:00Z", "d");
        row(tag + "-100x-done", "alice", "2026-01-01T11:00:00Z", "d");
        row(tag + "_u", "alice", "2026-01-01T12:00:00Z", "d");
        row(tag + "-u", "alice", "2026-01-01T13:00:00Z", "d");

        String percent = page("?target=" + q(tag + "-100%"));
        assertThat(percent).contains(tag + "-100%-done").doesNotContain(tag + "-100x-done");

        String underscore = page("?target=" + q(tag + "_"));
        assertThat(underscore).contains(tag + "_u").doesNotContain(tag + "-u");
    }

    @Test
    @DisplayName("a page holds 50 rows and the next page the rest")
    void pagesOf50() {
        OffsetDateTime start = OffsetDateTime.parse("2026-02-01T00:00:00Z");
        for (int i = 0; i < 51; i++) {
            row(tag + "-n%02d".formatted(i), "alice", start.plusMinutes(i).toString(), "d");
        }

        String first = page("?target=" + q(tag));
        String second = page("?target=" + q(tag) + "&page=1");

        assertThat(first.split(tag + "-n", -1).length - 1).isEqualTo(50);
        assertThat(first).contains(tag + "-n50").doesNotContain(tag + "-n00");
        assertThat(second).contains(tag + "-n00").doesNotContain(tag + "-n01");
        assertThat(first).contains("Older").doesNotContain("Newer");
        assertThat(second).contains("Newer");
    }

    @Test
    @DisplayName("a description with markup is shown escaped")
    void valuesAreHtmlEscaped() {
        row(tag + "-x", "alice", "2026-01-01T10:00:00Z", "<script>x</script>");

        String body = page("?target=" + q(tag));

        assertThat(body).contains("&lt;script&gt;x&lt;/script&gt;").doesNotContain("<script>x</script>");
    }

    @Test
    @DisplayName("only GET exists: POST, PUT and DELETE are refused")
    void onlyGetExists() {
        page("");

        assertThat(session().postForm("/audit", java.util.Map.of()).statusCode()).isEqualTo(405);
        assertThat(session().request("PUT", "/audit").statusCode()).isEqualTo(405);
        assertThat(session().request("DELETE", "/audit").statusCode()).isEqualTo(405);
    }
}
