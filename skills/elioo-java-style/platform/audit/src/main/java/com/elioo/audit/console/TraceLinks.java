package com.elioo.audit.console;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

import org.springframework.web.util.UriUtils;

import lombok.extern.slf4j.Slf4j;

/**
 * A link from a trace id to the tracing backend (GUIDE §17): {@code elioo.audit.trace-url-template} with
 * {@code {traceId}} in it. The id is URL-encoded into the template, so an id can never leave its place in the
 * URL, and the template must start with {@code http://} or {@code https://}, so a link can never be a
 * {@code javascript:} URL. Pages render it through an attribute ({@code th:href}), which Thymeleaf escapes.
 * No template, or a template that is not one: no links, and the page shows the id only.
 */
@Slf4j
public class TraceLinks {

    private static final String PLACEHOLDER = "{traceId}";

    private final String template;

    public TraceLinks(String template) {
        String candidate = template == null ? "" : template.strip();
        String lower = candidate.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            this.template = candidate;
        } else {
            this.template = null;
            if (!candidate.isEmpty()) {
                log.warn("elioo.audit.trace-url-template does not start with http:// or https://: trace ids show without links");
            }
        }
    }

    /** The link for {@code traceId}; null when there is none to give. */
    public String url(String traceId) {
        if (template == null || traceId == null || traceId.isBlank()) {
            return null;
        }
        return template.replace(PLACEHOLDER, UriUtils.encode(traceId, StandardCharsets.UTF_8));
    }
}
