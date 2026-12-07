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
 * CSRF is off under {@code /ff4j-console/**} and this filter takes its place: a request that
 * changes something (it has the parameter {@code op}, or its method is not GET) and names where it
 * came from ({@code Origin}, else {@code Referer}) is refused with 403 {@code AUTH_FORBIDDEN}
 * unless that place is this server. {@code Origin: null} names a place, and not this one.
 *
 * <p>"This server" is the scheme, host and port of the request as the container reports them,
 * which, behind the proxy, are the forwarded ones ({@code server.forward-headers-strategy}).
 * A request that names no origin passes: a browser always names one on a cross-site change, and a
 * non-browser has no session cookie to abuse.
 */
public final class OriginCheckFilter extends OncePerRequestFilter {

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
        String named = named(request);
        if (named != null && !named.equals(own(request))) {
            errors.write(request, response, ErrorCode.AUTH_FORBIDDEN);
            return;
        }
        chain.doFilter(request, response);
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
