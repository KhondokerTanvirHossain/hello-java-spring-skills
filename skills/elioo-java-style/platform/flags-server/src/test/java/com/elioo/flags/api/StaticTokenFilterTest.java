package com.elioo.flags.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import jakarta.servlet.ServletException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

@DisplayName("Static token filter")
class StaticTokenFilterTest {

    private static final String FIRST = "first-token-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String SECOND = "second-token-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

    private final StaticTokenFilter filter = new StaticTokenFilter(List.of(FIRST, SECOND), "FLAGS_READ");

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private Authentication run(String authorization) throws ServletException, java.io.IOException {
        SecurityContextHolder.clearContext();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/ff4j/store/groups/meds");
        if (authorization != null) {
            request.addHeader("Authorization", authorization);
        }
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request, new MockHttpServletResponse(), chain);
        assertThat(chain.getRequest()).as("the request always continues down the chain").isNotNull();
        return SecurityContextHolder.getContext().getAuthentication();
    }

    @Test
    @DisplayName("either configured token authenticates with the chain's authority")
    void matchesEitherToken() throws Exception {
        for (String token : List.of(FIRST, SECOND)) {
            Authentication authentication = run("Bearer " + token);

            assertThat(authentication).isNotNull();
            assertThat(authentication.isAuthenticated()).isTrue();
            assertThat(authentication.getAuthorities()).extracting(GrantedAuthority::getAuthority)
                    .containsExactly("FLAGS_READ");
        }
    }

    @Test
    @DisplayName("a prefix, a suffix, a case variant, a padded or an empty token does not authenticate")
    void rejectsPrefixSuffixAndCaseVariants() throws Exception {
        List<String> variants = List.of(FIRST.substring(1), FIRST.substring(0, FIRST.length() - 1), FIRST + "x",
                "x" + FIRST, FIRST.toUpperCase(), " " + FIRST, FIRST + " ", "", FIRST + "," + SECOND);

        for (String variant : variants) {
            assertThat(run("Bearer " + variant)).as("Bearer '%s'", variant).isNull();
        }
    }

    @Test
    @DisplayName("another scheme, no scheme or no header does not authenticate")
    void ignoresOtherSchemes() throws Exception {
        assertThat(run("Basic " + FIRST)).isNull();
        assertThat(run(FIRST)).isNull();
        assertThat(run("Bearer")).isNull();
        assertThat(run(null)).isNull();
    }
}
