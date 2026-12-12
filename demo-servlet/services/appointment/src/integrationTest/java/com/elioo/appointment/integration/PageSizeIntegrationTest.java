package com.elioo.appointment.integration;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.Pageable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.elioo.appointment.core.validation.PageSizeRule;
import com.elioo.appointment.integration.security.TestJwts;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A page size above 100 is refused, never clamped in silence (GUIDE §6, accepted: P39). Runs on the
 * kit alone: a test-only route that answers the page size it was given.
 */
@DisplayName("Page size cap")
@Import(PageSizeIntegrationTest.Pages.class)
class PageSizeIntegrationTest extends AbstractIntegrationTest {

    private static final String PAGES = "/api/v1/test/kit-a/pages";
    private static final JsonMapper JSON = new JsonMapper();

    @Value("${spring.data.web.pageable.max-page-size}")
    private String maxPageSizeProperty;

    /** Test-only route: answers the page size the resolver built. */
    @TestComponent
    @RestController
    static class Pages {

        @GetMapping(PAGES)
        int pages(Pageable pageable) {
            return pageable.getPageSize();
        }
    }

    private String get(String query, int status) {
        return restTestClient.get().uri(PAGES + query)
                .header("Authorization", "Bearer " + TestJwts.token("user-a", "KIT-A"))
                .exchange()
                .expectStatus().isEqualTo(status)
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();
    }

    private void assertSizeRefused(String query) {
        JsonNode error = JSON.readTree(get(query, 400)).path("error");
        assertThat(error.path("code").asString()).isEqualTo("FIELD_INVALID");
        assertThat(error.path("detail").asString()).isEqualTo("Invalid fields: size");
    }

    @Test
    @DisplayName("size=100 answers 100")
    void size100Answers100() {
        assertThat(get("?size=100", 200)).isEqualTo("100");
    }

    @Test
    @DisplayName("size=101 is 400 FIELD_INVALID naming size")
    void size101Is400FieldInvalidNamingSize() {
        assertSizeRefused("?size=101");
    }

    @Test
    @DisplayName("a size beyond int range is 400, never a 500 from a number parse")
    void hugeSizeIs400Not500() {
        assertSizeRefused("?size=99999999999");
    }

    @Test
    @DisplayName("a size in digits of another script above the cap is 400, never clamped to 100 in silence")
    void nonAsciiDigitsAboveTheCapAre400() {
        // 500 in fullwidth digits: Spring's resolver reads it as 500 (Integer.parseInt) and would clamp it
        String body = restTestClient.get().uri(PAGES + "?size={size}", "\uFF15\uFF10\uFF10")
                .header("Authorization", "Bearer " + TestJwts.token("user-a", "KIT-A"))
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();
        JsonNode error = JSON.readTree(body).path("error");
        assertThat(error.path("code").asString()).isEqualTo("FIELD_INVALID");
        assertThat(error.path("detail").asString()).isEqualTo("Invalid fields: size");
    }

    @Test
    @DisplayName("no size uses Spring's default of 20")
    void noSizeUsesTheDefault20() {
        assertThat(get("", 200)).isEqualTo("20");
    }

    @Test
    @DisplayName("a size that is not a number uses the default of 20")
    void garbageSizeUsesTheDefault20() {
        assertThat(get("?size=abc", 200)).isEqualTo("20");
    }

    @Test
    @DisplayName("the resolver's own cap is the rule's cap: the second net holds the same number")
    void maxPageSizePropertyMatchesTheRule() {
        assertThat(maxPageSizeProperty).isEqualTo(String.valueOf(PageSizeRule.MAX_PAGE_SIZE));
    }
}
