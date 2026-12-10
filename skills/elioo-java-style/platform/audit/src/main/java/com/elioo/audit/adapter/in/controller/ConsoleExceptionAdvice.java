package com.elioo.audit.adapter.in.controller;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;

import com.elioo.audit.core.util.exception.ErrorCodes;
import com.elioo.audit.store.StreamForkedException;

import lombok.extern.slf4j.Slf4j;

/**
 * A console page whose database, or whose self-audit write, failed answers 503 with {@code unavailable.html}:
 * a person at a browser gets a page, not the JSON envelope, and never a driver's message. A page is never
 * half-rendered: the self-audit row is written before the result is read, so a failure there means no data
 * was read. Only the console's controllers; ahead of the envelope handler, which answers the same failures as
 * JSON for any other caller.
 */
@ControllerAdvice(basePackages = "com.elioo.audit.adapter.in.controller")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Order(Ordered.HIGHEST_PRECEDENCE)
@Slf4j
public class ConsoleExceptionAdvice {

    /**
     * A request for another tenant's rows (R8): 403 and {@code refused.html}, as the security configuration answers a
     * user without the role. Handled here because the envelope handler would answer it as an unexpected error.
     */
    @ExceptionHandler(AccessDeniedException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public String refused() {
        return "refused";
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
