package com.elioo.flags.console;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;

import jakarta.servlet.ServletException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.filter.ForwardedHeaderFilter;

import com.elioo.flags.core.security.SecurityErrorWriter;

import tools.jackson.databind.json.JsonMapper;

@DisplayName("Console origin check")
class OriginCheckFilterTest {

    private static final String CONSOLE_FEATURES = "/ff4j-console/features";
    private static final String OWN = "http://localhost:8080";
    private static final String OTHER = "https://other.example";

    private final OriginCheckFilter filter = new OriginCheckFilter(
            new SecurityErrorWriter(Clock.systemUTC(), JsonMapper.builder().build(), "https://api.example/errors/"));

    private MockHttpServletRequest request(String method, String path, String op) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setServerName("localhost");
        request.setServerPort(8080);
        request.setScheme("http");
        if (op != null) {
            request.setParameter("op", op);
        }
        return request;
    }

    /** Runs the request through the filter; the response tells whether it passed. */
    private MockHttpServletResponse run(MockHttpServletRequest request) throws ServletException, java.io.IOException {
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request, response, chain);
        boolean passed = chain.getRequest() != null;
        assertThat(passed).as("the chain runs exactly when the answer is not 403").isEqualTo(response.getStatus() != 403);
        return response;
    }

    @Test
    @DisplayName("a GET without op passes, whatever it names")
    void getWithoutOpPasses() throws Exception {
        MockHttpServletRequest request = request("GET", CONSOLE_FEATURES, null);
        request.addHeader("Origin", OTHER);

        assertThat(run(request).getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("a change with no Sec-Fetch-Site that names no Origin and no Referer passes: an old browser or a"
            + " non-browser")
    void namingNothingPasses() throws Exception {
        assertThat(run(request("GET", CONSOLE_FEATURES, "disable")).getStatus()).isEqualTo(200);
    }

    @ParameterizedTest(name = "Sec-Fetch-Site: {0} is refused")
    @CsvSource({"same-site", "cross-site", "Cross-Site", "something-new"})
    @DisplayName("a GET change from another page that names no Origin and no Referer is refused by Sec-Fetch-Site")
    void secFetchSiteOtherThanSameOriginIsRefused(String site) throws Exception {
        MockHttpServletRequest request = request("GET", CONSOLE_FEATURES, "disable");
        request.addHeader("Sec-Fetch-Site", site);

        MockHttpServletResponse response = run(request);

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentAsString()).contains("AUTH_FORBIDDEN");
    }

    @ParameterizedTest(name = "Sec-Fetch-Site: {0} passes")
    @CsvSource({"same-origin", "none"})
    @DisplayName("a change from this server's own page, or one the user typed, passes by Sec-Fetch-Site")
    void secFetchSiteSameOriginOrNonePasses(String site) throws Exception {
        MockHttpServletRequest request = request("GET", CONSOLE_FEATURES, "disable");
        request.addHeader("Sec-Fetch-Site", site);

        assertThat(run(request).getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("Sec-Fetch-Site: same-origin does not excuse a foreign Origin")
    void sameOriginFetchWithAForeignOriginIsRefused() throws Exception {
        MockHttpServletRequest request = request("POST", CONSOLE_FEATURES, null);
        request.addHeader("Sec-Fetch-Site", "same-origin");
        request.addHeader("Origin", OTHER);

        assertThat(run(request).getStatus()).isEqualTo(403);
    }

    @Test
    @DisplayName("a change from this server's own origin passes")
    void ownOriginPasses() throws Exception {
        MockHttpServletRequest request = request("GET", CONSOLE_FEATURES, "disable");
        request.addHeader("Origin", OWN);

        assertThat(run(request).getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("a foreign Origin is 403 AUTH_FORBIDDEN in the error envelope")
    void foreignOriginIsRefused() throws Exception {
        MockHttpServletRequest request = request("GET", CONSOLE_FEATURES, "disable");
        request.addHeader("Origin", OTHER);

        MockHttpServletResponse response = run(request);

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentAsString()).contains("AUTH_FORBIDDEN");
    }

    @Test
    @DisplayName("Origin: null counts as present and foreign")
    void nullOriginIsRefused() throws Exception {
        MockHttpServletRequest request = request("GET", CONSOLE_FEATURES, "disable");
        request.addHeader("Origin", "null");

        assertThat(run(request).getStatus()).isEqualTo(403);
    }

    @Test
    @DisplayName("with no Origin, a Referer from another host is refused and one from this server passes")
    void refererStandsInForOrigin() throws Exception {
        MockHttpServletRequest foreign = request("GET", CONSOLE_FEATURES, "disable");
        foreign.addHeader("Referer", OTHER + "/page?x=1");
        MockHttpServletRequest own = request("GET", CONSOLE_FEATURES, "disable");
        own.addHeader("Referer", OWN + "/ff4j-console/");

        assertThat(run(foreign).getStatus()).isEqualTo(403);
        assertThat(run(own).getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("an Origin that wins over a Referer: a foreign Origin is refused even with an own Referer")
    void originWinsOverReferer() throws Exception {
        MockHttpServletRequest request = request("POST", CONSOLE_FEATURES, null);
        request.addHeader("Origin", OTHER);
        request.addHeader("Referer", OWN + "/ff4j-console/");

        assertThat(run(request).getStatus()).isEqualTo(403);
    }

    @Test
    @DisplayName("a POST passes from the same origin and is refused from another")
    void postIsChecked() throws Exception {
        MockHttpServletRequest same = request("POST", CONSOLE_FEATURES, null);
        same.addHeader("Origin", OWN);
        MockHttpServletRequest foreign = request("POST", CONSOLE_FEATURES, null);
        foreign.addHeader("Origin", OTHER);

        assertThat(run(same).getStatus()).isEqualTo(200);
        assertThat(run(foreign).getStatus()).isEqualTo(403);
    }

    @ParameterizedTest(name = "{0} is the same origin as {1}")
    @CsvSource({
            "https://localhost, https, localhost, 443",
            "HTTPS://LOCALHOST:443, https, localhost, 443",
            "http://localhost, http, localhost, 80",
            "http://localhost:8080, http, localhost, 8080"})
    @DisplayName("scheme and host ignore case, and a default port may be left out")
    void sameOriginIsComparedByValue(String origin, String scheme, String host, int port) throws Exception {
        MockHttpServletRequest request = request("POST", CONSOLE_FEATURES, null);
        request.setScheme(scheme);
        request.setServerName(host);
        request.setServerPort(port);
        request.addHeader("Origin", origin);

        assertThat(run(request).getStatus()).isEqualTo(200);
    }

    @ParameterizedTest(name = "{0} is not this server")
    @CsvSource({"http://localhost:9090", "https://localhost:8080", "http://localhost.evil.example:8080", "garbage"})
    @DisplayName("another port, scheme, host or a value that is no URL is refused")
    void differentPartsAreRefused(String origin) throws Exception {
        MockHttpServletRequest request = request("POST", CONSOLE_FEATURES, null);
        request.addHeader("Origin", origin);

        assertThat(run(request).getStatus()).isEqualTo(403);
    }

    @Test
    @DisplayName("behind the proxy, this server is what X-Forwarded-Proto and X-Forwarded-Host say")
    void forwardedHeadersMakeTheOwnOrigin() throws Exception {
        MockHttpServletResponse viaProxy = new MockHttpServletResponse();
        MockFilterChain reached = new MockFilterChain();
        MockHttpServletResponse viaInternalName = new MockHttpServletResponse();
        MockFilterChain refusedChain = new MockFilterChain();

        forwarded("https://flags.example.org").doFilter(viaProxy, reached);
        forwarded(OWN).doFilter(viaInternalName, refusedChain);

        assertThat(viaProxy.getStatus()).isEqualTo(200);
        assertThat(reached.getRequest()).isNotNull();
        assertThat(viaInternalName.getStatus()).as("the container's own name is no longer this server").isEqualTo(403);
        assertThat(refusedChain.getRequest()).isNull();
    }

    /** A request as Spring's {@link ForwardedHeaderFilter} (on in the server) rewrites it before security runs. */
    private Forwarded forwarded(String origin) {
        MockHttpServletRequest request = request("POST", CONSOLE_FEATURES, null);
        request.addHeader("X-Forwarded-Proto", "https");
        request.addHeader("X-Forwarded-Host", "flags.example.org");
        request.addHeader("Origin", origin);
        return (response, chain) -> new ForwardedHeaderFilter().doFilter(request, response,
                (forwardedRequest, forwardedResponse) -> filter.doFilter(forwardedRequest, forwardedResponse, chain));
    }

    @FunctionalInterface
    private interface Forwarded {
        void doFilter(MockHttpServletResponse response, MockFilterChain chain) throws ServletException, java.io.IOException;
    }

    @Test
    @DisplayName("a path outside the console is never checked")
    void outsideTheConsoleIsNeverChecked() throws Exception {
        MockHttpServletRequest request = request("POST", "/logout", "disable");
        request.addHeader("Origin", OTHER);
        MockHttpServletRequest lookalike = request("POST", "/ff4j-console-other/x", null);
        lookalike.addHeader("Origin", OTHER);

        assertThat(run(request).getStatus()).isEqualTo(200);
        assertThat(run(lookalike).getStatus()).isEqualTo(200);
    }
}
