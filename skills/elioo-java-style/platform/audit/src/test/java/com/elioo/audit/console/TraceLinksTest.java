package com.elioo.audit.console;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("TraceLinks")
class TraceLinksTest {

    @Test
    @DisplayName("the trace id is URL-encoded into the template")
    void encodesTheTraceId() {
        TraceLinks links = new TraceLinks("https://traces.example/t/{traceId}?x=1");

        assertThat(links.url("4bf92f35")).isEqualTo("https://traces.example/t/4bf92f35?x=1");
        assertThat(links.url("a/b?c#d e\"<>")).isEqualTo("https://traces.example/t/a%2Fb%3Fc%23d%20e%22%3C%3E?x=1");
    }

    @Test
    @DisplayName("no link without a template, a trace id, or an http(s) template")
    void noLinkWhenNotUsable() {
        assertThat(new TraceLinks(null).url("abc")).isNull();
        assertThat(new TraceLinks("  ").url("abc")).isNull();
        assertThat(new TraceLinks("javascript:alert({traceId})").url("abc")).isNull();
        assertThat(new TraceLinks("//evil.example/{traceId}").url("abc")).isNull();
        assertThat(new TraceLinks("https://t.example/{traceId}").url(null)).isNull();
        assertThat(new TraceLinks("https://t.example/{traceId}").url(" ")).isNull();
        assertThat(new TraceLinks("http://t.example/{traceId}").url("abc")).isEqualTo("http://t.example/abc");
    }
}
