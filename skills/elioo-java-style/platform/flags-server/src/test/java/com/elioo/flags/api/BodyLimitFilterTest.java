package com.elioo.flags.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Arrays;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import com.elioo.flags.core.security.SecurityErrorWriter;

import tools.jackson.databind.json.JsonMapper;

@DisplayName("Registration body limit")
class BodyLimitFilterTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final BodyLimitFilter filter = new BodyLimitFilter(
            new SecurityErrorWriter(Clock.systemUTC(), JSON, "https://api.example/errors/"));

    @Test
    @DisplayName("a Content-Length over 256 KB is 413 REQUEST_TOO_LARGE before a byte is read")
    void declaredLengthOverTheLimitIsRefusedUnread() throws Exception {
        EndlessBody body = new EndlessBody();
        MockHttpServletRequest request = request(body, BodyLimitFilter.MAX_BYTES + 1L);
        MockFilterChain chain = new MockFilterChain();
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(JSON.readTree(response.getContentAsString()).at("/error/code").asString())
                .isEqualTo("REQUEST_TOO_LARGE");
        assertThat(chain.getRequest()).isNull();
        assertThat(body.read).isZero();
    }

    @Test
    @DisplayName("a body with no length is read to 256 KB + 1 byte at most, then refused (Review Focus 5)")
    void endlessBodyIsReadOneByteOverTheLimitAtMost() throws Exception {
        EndlessBody body = new EndlessBody();
        MockFilterChain chain = new MockFilterChain();
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request(body, -1), response, chain);

        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(chain.getRequest()).isNull();
        assertThat(body.read).isEqualTo(BodyLimitFilter.MAX_BYTES + 1L);
    }

    @Test
    @DisplayName("a body of exactly 256 KB reaches the handler whole, with its length")
    void bodyAtTheLimitPassesWhole() throws Exception {
        byte[] content = new byte[BodyLimitFilter.MAX_BYTES];
        Arrays.fill(content, (byte) 'x');
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/flags/registrations");
        request.setContent(content);
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, new MockHttpServletResponse(), chain);

        assertThat(chain.getRequest()).isNotNull();
        assertThat(chain.getRequest().getInputStream().readAllBytes()).isEqualTo(content);
        assertThat(chain.getRequest().getContentLengthLong()).isEqualTo(content.length);
    }

    @Test
    @DisplayName("the handler can read the passed body as text too")
    void passedBodyReadsAsText() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/flags/registrations");
        request.setContent("{\"service\":\"meds\"}".getBytes(StandardCharsets.UTF_8));
        request.setCharacterEncoding("UTF-8");
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, new MockHttpServletResponse(), chain);

        assertThat(chain.getRequest().getReader().readLine()).isEqualTo("{\"service\":\"meds\"}");
    }

    /** A request whose body is {@code body}, declaring {@code length} (-1: none, as when chunked). */
    private static MockHttpServletRequest request(EndlessBody body, long length) {
        return new MockHttpServletRequest("POST", "/flags/registrations") {
            @Override
            public ServletInputStream getInputStream() {
                return body;
            }

            @Override
            public long getContentLengthLong() {
                return length;
            }

            @Override
            public int getContentLength() {
                return (int) Math.min(length, Integer.MAX_VALUE);
            }
        };
    }

    /** A chunked body that never ends, counting what was read from it. */
    private static final class EndlessBody extends ServletInputStream {

        private long read;

        @Override
        public int read() throws IOException {
            read++;
            return 'x';
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            Arrays.fill(buffer, offset, offset + length, (byte) 'x');
            read += length;
            return length;
        }

        @Override
        public boolean isFinished() {
            return false;
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setReadListener(ReadListener listener) {
            throw new UnsupportedOperationException();
        }
    }
}
