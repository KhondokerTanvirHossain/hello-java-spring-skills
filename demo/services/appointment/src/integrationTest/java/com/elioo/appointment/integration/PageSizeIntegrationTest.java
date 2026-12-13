package com.elioo.appointment.integration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.Pageable;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.elioo.appointment.integration.security.TestJwts;

/**
 * A page size above 100 is refused, never clamped in silence (GUIDE §6, accepted: P39). Runs on the
 * kit alone: a test-only route that answers the page size it was given.
 */
@DisplayName("Page size cap")
@Import(PageSizeIntegrationTest.Pages.class)
class PageSizeIntegrationTest extends AbstractIntegrationTest {

    private static final String PAGES = "/api/v1/test/kit-a/pages";

    /** Test-only route: answers the page size the resolver built. */
    @TestComponent
    @RestController
    static class Pages {

        @GetMapping(PAGES)
        int pages(Pageable pageable) {
            return pageable.getPageSize();
        }
    }

    private WebTestClient.ResponseSpec get(String query) {
        return webTestClient.get().uri(PAGES + query)
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a", "KIT-A")))
                .exchange();
    }

    private void assertSizeRefused(String query) {
        get(query)
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("FIELD_INVALID")
                .jsonPath("$.error.detail").isEqualTo("Invalid fields: size");
    }

    @Test
    @DisplayName("size=100 answers 100")
    void size100Answers100() {
        get("?size=100").expectStatus().isOk().expectBody(String.class).isEqualTo("100");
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
        webTestClient.get().uri(PAGES + "?size={size}", "\uFF15\uFF10\uFF10")
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a", "KIT-A")))
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("FIELD_INVALID")
                .jsonPath("$.error.detail").isEqualTo("Invalid fields: size");
    }

    @Test
    @DisplayName("no size uses Spring's default of 20")
    void noSizeUsesTheDefault20() {
        get("").expectStatus().isOk().expectBody(String.class).isEqualTo("20");
    }

    @Test
    @DisplayName("a size that is not a number uses the default of 20")
    void garbageSizeUsesTheDefault20() {
        get("?size=abc").expectStatus().isOk().expectBody(String.class).isEqualTo("20");
    }
}
