package com.elioo.audit.adapter.in.controller;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.servlet.ModelAndView;

import com.elioo.audit.console.ConsoleActors;
import com.elioo.audit.console.ConsoleAuditor;
import com.elioo.audit.console.ConsoleScope;
import com.elioo.audit.console.RemovedTenantException;
import com.elioo.audit.core.util.exception.ErrorCodes;
import com.elioo.audit.store.StreamForkedException;

import lombok.extern.slf4j.Slf4j;

/**
 * A console page whose database, or whose self-audit write, failed answers 503 with {@code unavailable.html}:
 * a person at a browser gets a page, not the JSON envelope, and never a driver's message. A page is never
 * half-rendered: the self-audit row is written before the result is read, so a failure there means no data
 * was read. Only the console's controllers; ahead of the envelope handler, which answers the same failures as
 * JSON for any other caller.
 *
 * <p>A signed-in auditor refused rows or a page their scope does not cover (another tenant, an unusable tenant claim, a
 * platform page) gets {@code refused-scope.html} and a {@code ACCESS_REFUSED} row, written before the page: the page says
 * the refusal was recorded, so it is. The row is in the user's own tenant's console stream, or in {@code console} for a
 * user of no tenant or an unusable claim ({@link ConsoleScope#rowTenant(Authentication, boolean)}). A row that cannot
 * be written answers 503, as a search does. An action about a removed tenant gets the same page; its refusal row is
 * already written ({@link RemovedTenantException}).
 */
@ControllerAdvice(basePackages = "com.elioo.audit.adapter.in.controller")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Order(Ordered.HIGHEST_PRECEDENCE)
@Slf4j
public class ConsoleExceptionAdvice {

    private final ConsoleAuditor auditor;
    private final boolean tenancy;

    public ConsoleExceptionAdvice(ConsoleAuditor auditor) {
        this(auditor, false);
    }

    /** @param tenancy {@code elioo.audit.tenancy.enabled}: a tenant user's refusal is a row of their tenant's console */
    @Autowired
    public ConsoleExceptionAdvice(ConsoleAuditor auditor,
            @Value("${elioo.audit.tenancy.enabled:false}") boolean tenancy) {
        this.auditor = Objects.requireNonNull(auditor, "auditor");
        this.tenancy = tenancy;
    }

    /**
     * A request outside the user's scope (R8): another tenant's rows, an unusable tenant claim, a platform page. 403 and
     * {@code refused-scope.html}, after an {@code ACCESS_REFUSED} row naming the path, the {@code tenant} asked for (when
     * one was) and the reason. Handled here because the envelope handler would answer it as an unexpected error, and
     * the security chain's handler never sees it.
     */
    @ExceptionHandler(AccessDeniedException.class)
    public ModelAndView refused(AccessDeniedException e, HttpServletRequest request) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null) {
            Map<String, String> query = new LinkedHashMap<>();
            query.put("path", request.getRequestURI());
            String tenant = request.getParameter("tenant");
            if (tenant != null) {
                query.put("tenant", tenant);
            }
            query.put("reason", e instanceof ConsoleScope.OutOfScope outOfScope ? outOfScope.reason() : "access denied");
            try {
                auditor.record(ConsoleAuditor.Action.ACCESS_REFUSED, ConsoleScope.rowTenant(authentication, tenancy),
                        ConsoleActors.actor(authentication), ConsoleActors.roles(authentication), null, query);
            } catch (RemovedTenantException removed) {
                // The user's own tenant was removed: the refusal is in console already.
                return new ModelAndView("refused-scope", HttpStatus.FORBIDDEN);
            } catch (DataAccessException | TransactionException unrecorded) {
                // StreamForkedException (the console's unavailable case too) is a DataAccessException.
                return new ModelAndView(unavailable(unrecorded, request), HttpStatus.SERVICE_UNAVAILABLE);
            }
        }
        return new ModelAndView("refused-scope", HttpStatus.FORBIDDEN);
    }

    /**
     * A search, export or verify about a tenant that was removed (T§5.7): nothing was read, and the refusal is a row of
     * {@code console} already. 403 and {@code refused-scope.html}, as any read outside the user's scope.
     */
    @ExceptionHandler(RemovedTenantException.class)
    public ModelAndView removedTenant(RemovedTenantException e) {
        return new ModelAndView("refused-scope", HttpStatus.FORBIDDEN);
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class, StreamForkedException.class})
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public String unavailable(Exception e, HttpServletRequest request) {
        // The class names only: a failed insert's message can quote the row, which holds the query's values.
        Throwable cause = e.getCause();
        log.error("Console unavailable at {}: {}, caused by {}", request.getRequestURI(), ErrorCodes.of(e),
                cause == null ? "none" : ErrorCodes.of(cause));
        return "unavailable";
    }
}
