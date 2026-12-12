package com.elioo.appointment.core.adapter.in.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.data.domain.Pageable;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

import com.elioo.appointment.core.validation.PageSizeRule;

/**
 * Refuses a page {@code size} above the cap before the controller runs (GUIDE §6, accepted: P39).
 * Spring's own resolver clamps in silence; this answers 400 {@code FIELD_INVALID} instead. It
 * reads the raw parameter, so a value beyond {@code int} range is refused too, never a parse error.
 * The {@link PageSizeRule}'s {@code AppException} reaches {@code GlobalExceptionHandler}.
 */
public class PageSizeInterceptor implements HandlerInterceptor {

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (handler instanceof HandlerMethod method && takesPageable(method)) {
            PageSizeRule.check(request.getParameter(PageSizeRule.SIZE_PARAMETER));
        }
        return true;
    }

    private static boolean takesPageable(HandlerMethod method) {
        for (var parameter : method.getMethodParameters()) {
            if (Pageable.class.isAssignableFrom(parameter.getParameterType())) {
                return true;
            }
        }
        return false;
    }
}
