package {{root}}.core.flags;

import java.io.IOException;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

import {{root}}.core.filters.HeaderNames;
import {{root}}.core.security.CallerArgumentResolver;
import {{root}}.core.security.SecurityErrorWriter;
import {{root}}.core.validation.ErrorCode;

import dev.openfeature.sdk.Client;
import lombok.extern.slf4j.Slf4j;

/**
 * The route gate's switch, servlet stack (P41, spec §4): a released controller route whose flag is
 * off for the caller is answered here, 503 {@code FEATURE_DISABLED} in the envelope, with one WARN
 * line (decision, flag, pattern, trace id; never a request value) and nothing else logged. The
 * response names neither the flag nor the route.
 *
 * <p>A {@code HandlerInterceptor}: it runs inside the {@code DispatcherServlet}, so after the
 * security chain, and after handler mapping. It acts only on a request {@link FeatureGateMapping}
 * matched to a released route (the {@link FeatureGateMapping#ROUTE_FLAG} attribute): actuator's,
 * Spring's own and static-resource handlers pass. An {@code @Unreleased} route needs nothing here:
 * when its flag is not on, {@link FeatureGateMapping} has already left it unmatched, so the
 * request was answered as for a route that does not exist. The check is an in-memory lookup.
 */
@Slf4j
public class FeatureGateInterceptor implements HandlerInterceptor {

    private final Client flags;
    private final SecurityErrorWriter errorWriter;

    public FeatureGateInterceptor(Client flags, SecurityErrorWriter errorWriter) {
        this.flags = flags;
        this.errorWriter = errorWriter;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        // An async re-dispatch continues a request the gate already let through.
        if (!(request.getAttribute(FeatureGateMapping.ROUTE_FLAG) instanceof String flag)
                || request.getDispatcherType() == DispatcherType.ASYNC) {
            return true;
        }
        RouteDecision decision = RouteGateRule.decide(flags, flag, false, CallerArgumentResolver.currentOrNull());
        if (decision == RouteDecision.ALLOW) {
            return true;
        }
        log.warn("Route refused: decision={}, flag={}, pattern={}, traceId={}", decision, flag,
                request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE),
                response.getHeader(HeaderNames.TRACE_ID));
        errorWriter.respond(request, response, ErrorCode.FEATURE_DISABLED);
        return false;
    }
}
