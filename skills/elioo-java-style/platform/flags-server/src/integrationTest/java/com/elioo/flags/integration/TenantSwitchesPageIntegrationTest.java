package com.elioo.flags.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.elioo.flags.tenant.TenantOverrides;

/** The console page of per-tenant switches (T§5.7): every route flag with the tenant's override; changes are audited as the user. */
@DisplayName("Tenant switches page")
class TenantSwitchesPageIntegrationTest extends AbstractTenantTest {

    private static final String PAGE = "/flags/tenant-switches";

    @Autowired
    private TenantOverrides overrides;

    private String pageOf(ConsoleSession session) {
        HttpResponse<String> answer = session.get(PAGE + "?tenant=" + slug);
        assertThat(answer.statusCode()).isEqualTo(200);
        return answer.body();
    }

    /** The page's row of a route flag, up to its closing tag. */
    private static String row(String page, String escapedUid) {
        int at = page.indexOf(escapedUid);
        assertThat(at).as("row of " + escapedUid).isNotNegative();
        return page.substring(at, page.indexOf("</tr>", at));
    }

    @Test
    @DisplayName("every route flag is listed with its global value and the tenant's override; other features are not")
    void pageListsEveryRouteFlagWithTheTenantsOverride() {
        String plain = route("plain");
        String off = route("off");
        rawFeatures.create(new org.ff4j.core.Feature("t9-not-a-route-" + tag, true, "d", "g"));
        overrides.set(slug, Map.of(off, false));

        String page = pageOf(signInAsAdmin());

        assertThat(row(page, plain)).contains("class=\"global\">on<").contains("class=\"tenant\">-<");
        assertThat(row(page, off)).contains("class=\"global\">on<").contains("class=\"tenant\">off<");
        assertThat(page).doesNotContain("t9-not-a-route-" + tag).contains(slug);
    }

    @Test
    @DisplayName("switching a route off for one tenant leaves the global flag on; the change is audited as the user")
    void switchingOffForOneTenantLeavesGlobalOn() {
        String uid = route("sw/{id}");
        ConsoleSession session = signInAsAdmin();
        pageOf(session);

        HttpResponse<String> answer = session.postForm(PAGE + "/" + slug + "/" + uid.replace("{", "%7B").replace("}", "%7D"),
                Map.of("value", "false"));

        assertThat(answer.statusCode()).isEqualTo(302);
        assertThat(session.location(answer)).isEqualTo(PAGE + "?tenant=" + slug);
        assertThat(rawFeatures.read(uid).isEnable()).isTrue();
        assertThat(overrides.get(slug)).containsExactly(Map.entry(uid, false));
        assertThat(auditRows("tenant." + slug + "." + uid)).singleElement()
                .satisfies(audit -> assertThat(audit).containsEntry("actor", ADMIN_USERNAME)
                        .containsEntry("actor_type", "USER").containsEntry("action", "CREATE"));
        assertThat(row(pageOf(session), uid)).contains("class=\"tenant\">off<");
    }

    @Test
    @DisplayName("clear removes the override")
    void clearRemovesTheOverride() {
        String uid = route("clear");
        overrides.set(slug, Map.of(uid, false));
        ConsoleSession session = signInAsAdmin();
        pageOf(session);

        HttpResponse<String> answer = session.postForm(PAGE + "/" + slug + "/" + uid, Map.of("value", "clear"));

        assertThat(answer.statusCode()).isEqualTo(302);
        assertThat(overrides.get(slug)).isEmpty();
        assertThat(auditRows("tenant." + slug + "." + uid)).extracting(audit -> audit.get("action"))
                .containsExactly("CREATE", "DELETE");
    }

    @Test
    @DisplayName("a post without the CSRF token is refused and changes nothing")
    void csrfRequired() {
        String uid = route("csrf");
        ConsoleSession session = signInAsAdmin();
        pageOf(session);

        HttpResponse<String> answer = session.postFormWithoutCsrf(PAGE + "/" + slug + "/" + uid,
                Map.of("value", "false"), Map.of());

        assertThat(answer.statusCode()).isEqualTo(403);
        assertThat(overrides.get(slug)).isEmpty();
    }

    @Test
    @DisplayName("a slug that is not [a-z][a-z0-9-]{1,30}, or a value that is not true, false or clear, is 400")
    void badSlugIs400() {
        String uid = route("bad");
        ConsoleSession session = signInAsAdmin();
        pageOf(session);

        HttpResponse<String> badPage = session.get(PAGE + "?tenant=Bad_Slug");
        HttpResponse<String> badPost = session.postForm(PAGE + "/Bad_Slug/" + uid, Map.of("value", "false"));
        HttpResponse<String> badValue = session.postForm(PAGE + "/" + slug + "/" + uid, Map.of("value", "maybe"));
        HttpResponse<String> badUid = session.postForm(PAGE + "/" + slug + "/route.GET./nothing-" + tag,
                Map.of("value", "false"));

        assertThat(badPage.statusCode()).isEqualTo(400);
        assertThat(badPost.statusCode()).isEqualTo(400);
        assertThat(badValue.statusCode()).isEqualTo(400);
        assertThat(badUid.statusCode()).isEqualTo(400);
        assertThat(overrides.get(slug)).isEmpty();
    }

    @Test
    @DisplayName("a route name and a slug are escaped in the page, never written as markup")
    void valuesAreHtmlEscaped() {
        String uid = "route.GET./" + tag + "/<b>x</b>";
        rawFeatures.create(new org.ff4j.core.Feature(uid, true, "d", "svc-" + tag));
        ConsoleSession session = signInAsAdmin();

        String page = pageOf(session);
        HttpResponse<String> attack = session.get(PAGE + "?tenant=%3Cscript%3Ealert(1)%3C/script%3E");

        assertThat(page).contains("&lt;b&gt;x&lt;/b&gt;").doesNotContain("<b>x</b>");
        assertThat(attack.statusCode()).isEqualTo(400);
        assertThat(attack.body()).doesNotContain("<script>");
    }

    @Test
    @DisplayName("without a tenant the page asks for one; an anonymous visitor is sent to sign in")
    void askForATenant() {
        ConsoleSession session = signInAsAdmin();
        ConsoleSession anonymous = ConsoleSession.anonymous(baseUrl());

        HttpResponse<String> blank = session.get(PAGE);
        HttpResponse<String> refused = anonymous.get(PAGE);

        assertThat(blank.statusCode()).isEqualTo(200);
        assertThat(blank.body()).contains("name=\"tenant\"");
        assertThat(refused.statusCode()).isEqualTo(302);
        assertThat(anonymous.location(refused)).startsWith("/login");
    }
}
