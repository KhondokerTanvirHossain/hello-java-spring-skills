package com.elioo.flags.console;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.web.filter.OncePerRequestFilter;

import com.elioo.flags.core.security.SecurityErrorWriter;
import com.elioo.flags.core.validation.ErrorCode;

/**
 * The console's guard against cross-site requests (§6.4). ff4j's pages carry no CSRF token, so
 * CSRF is off under {@code /ff4j-console/**} and this filter takes its place, for a request that
 * changes something (it has the parameter {@code op}, or its method is not GET). ff4j changes state
 * on GET too: {@code op=enable}/{@code disable}, a permission's or a property's removal, ff4j's own
 * audit switch.
 *
 * <ol>
 *   <li>{@code Sec-Fetch-Site}, which a browser sets itself and a page cannot: only {@code same-origin} and
 *       {@code none} (a typed address, a bookmark) pass; {@code same-site}, {@code cross-site} and any other
 *       value are refused. A top-level GET or an image from another page carries no {@code Origin} and may
 *       carry no {@code Referer}, so without this a cross-site GET could still change a flag.</li>
 *   <li>Then the place the request names ({@code Origin}, else {@code Referer}) must be this server.
 *       {@code Origin: null} names a place, and not this one.</li>
 * </ol>
 * A refusal is 403 {@code AUTH_FORBIDDEN}.
 *
 * <p>"This server" is the scheme, host and port of the request as the container reports them,
 * which, behind the proxy, are the forwarded ones ({@code server.forward-headers-strategy}).
 * A request with no {@code Sec-Fetch-Site} that names no origin passes: that is an old browser or a
 * non-browser, and a non-browser has no session cookie to abuse.
 */
public final class OriginCheckFilter extends OncePerRequestFilter {

    /** The fetch metadata header a browser sets on every request (Fetch standard), out of a page's reach. */
    static final String SEC_FETCH_SITE = "Sec-Fetch-Site";
    private static final int HTTP_PORT = 80;
    private static final int HTTPS_PORT = 443;

    private final SecurityErrorWriter errors;

    public OriginCheckFilter(SecurityErrorWriter errors) {
        this.errors = errors;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        boolean inConsole = path.equals(ConsoleServletConfig.CONSOLE_PATH)
                || path.startsWith(ConsoleServletConfig.CONSOLE_PATH + "/");
        boolean changes = request.getParameter("op") != null
                || !HttpMethod.GET.matches(request.getMethod());
        return !inConsole || !changes;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String site = request.getHeader(SEC_FETCH_SITE);
        if (site != null && !sameOriginOrTyped(site)) {
            errors.write(request, response, ErrorCode.AUTH_FORBIDDEN);
            return;
        }
        String named = named(request);
        if (named != null && !named.equals(own(request))) {
            errors.write(request, response, ErrorCode.AUTH_FORBIDDEN);
            return;
        }
        chain.doFilter(request, response);
    }

    /** {@code same-origin}, or {@code none}: a request the user started from no page. */
    private static boolean sameOriginOrTyped(String site) {
        String value = site.strip().toLowerCase(Locale.ROOT);
        return value.equals("same-origin") || value.equals("none");
    }

    /** The origin the request names: its {@code Origin}, else its {@code Referer}'s; null when it names none. */
    private static String named(HttpServletRequest request) {
        String origin = request.getHeader(HttpHeaders.ORIGIN);
        if (origin != null) {
            return originOf(origin);
        }
        String referer = request.getHeader(HttpHeaders.REFERER);
        return referer == null ? null : originOf(referer);
    }

    /** scheme://host[:port] of a URL, lower-cased with the default port dropped; a value that is not one stays as it is. */
    private static String originOf(String value) {
        try {
            URI uri = new URI(value);
            if (uri.getScheme() == null || uri.getHost() == null) {
                return value;
            }
            return format(uri.getScheme(), uri.getHost(), uri.getPort());
        } catch (URISyntaxException notAUrl) {
            return value;
        }
    }

    private static String own(HttpServletRequest request) {
        return format(request.getScheme(), request.getServerName(), request.getServerPort());
    }

    private static String format(String scheme, String host, int port) {
        String lowerScheme = scheme.toLowerCase(Locale.ROOT);
        boolean isDefault = port < 0
                || port == HTTP_PORT && lowerScheme.equals("http")
                || port == HTTPS_PORT && lowerScheme.equals("https");
        return lowerScheme + "://" + host.toLowerCase(Locale.ROOT) + (isDefault ? "" : ":" + port);
    }
}
