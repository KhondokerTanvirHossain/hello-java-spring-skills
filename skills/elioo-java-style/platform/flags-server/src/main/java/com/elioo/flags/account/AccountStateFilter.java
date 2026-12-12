package com.elioo.flags.account;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import com.elioo.flags.console.ConsoleServletConfig;

/**
 * The signed-in account's state, read on every request of chain 3 right after authentication
 * (§6.2). A session outlives a change to its account, so the row decides, not the session:
 * <ul>
 *   <li>an account disabled (or gone) since sign-in, or whose credentials version has moved on
 *       from the one the session signed in with (a password change elsewhere, a reset, a disable
 *       even if enabled again since; see {@link ConsolePrincipal}): its session ends and the browser
 *       goes to {@value #LOGIN}. A session with no version never went through sign-in and ends too;</li>
 *   <li>a temporary password: every path goes to {@value #PASSWORD_PAGE}, except that page,
 *       {@code /logout} and the console's static assets.</li>
 * </ul>
 * Not a bean: as one, the servlet container would run it a second time, outside the chain.
 */
public final class AccountStateFilter extends OncePerRequestFilter {

    static final String LOGIN = "/login";
    static final String PASSWORD_PAGE = "/account/password";

    private static final Logger LOG = LoggerFactory.getLogger(AccountStateFilter.class);

    private final ConsoleUsers users;
    private final List<RequestMatcher> whileTemporary;

    public AccountStateFilter(ConsoleUsers users) {
        this.users = users;
        PathPatternRequestMatcher.Builder paths = PathPatternRequestMatcher.withDefaults();
        this.whileTemporary = List.of(paths.matcher(PASSWORD_PAGE), paths.matcher("/logout"),
                paths.matcher(ConsoleServletConfig.CONSOLE_PATH + "/static/**"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContextHolderStrategy().getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            chain.doFilter(request, response);
            return;
        }
        Optional<ConsoleUser> user = users.findByUsername(authentication.getName());
        HttpSession session = request.getSession(false);
        Long signedInWith = session == null ? null : ConsolePrincipal.stampOf(session);
        if (user.isEmpty() || !user.get().enabled() || signedInWith == null
                || signedInWith != user.get().credentialsVersion()) {
            LOG.info("Session ended: its console account is disabled or its password has changed");
            if (session != null) {
                session.invalidate();
            }
            SecurityContextHolder.getContextHolderStrategy().clearContext();
            response.sendRedirect(request.getContextPath() + LOGIN);
            return;
        }
        if (user.get().mustChangePassword() && whileTemporary.stream().noneMatch(path -> path.matches(request))) {
            response.sendRedirect(request.getContextPath() + PASSWORD_PAGE);
            return;
        }
        chain.doFilter(request, response);
    }
}
