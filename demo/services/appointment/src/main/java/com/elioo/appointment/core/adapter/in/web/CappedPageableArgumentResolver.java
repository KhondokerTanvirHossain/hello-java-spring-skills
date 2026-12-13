package com.elioo.appointment.core.adapter.in.web;

import org.springframework.core.MethodParameter;
import org.springframework.data.web.ReactivePageableHandlerMethodArgumentResolver;
import org.springframework.web.reactive.BindingContext;
import org.springframework.web.reactive.result.method.SyncHandlerMethodArgumentResolver;
import org.springframework.web.server.ServerWebExchange;

import com.elioo.appointment.core.validation.PageSizeRule;

/**
 * Resolves a controller's {@code Pageable} with the cap (GUIDE §6, accepted: P39): a {@code size}
 * above 100 answers 400 {@code FIELD_INVALID} instead of Spring's silent clamp. The check reads the
 * raw parameter, so a value beyond {@code int} range is refused too, never a parse error. Sizes
 * within the cap, and the default, are resolved by Spring's own resolver, which keeps its own cap of
 * 100 as a second net.
 */
public class CappedPageableArgumentResolver implements SyncHandlerMethodArgumentResolver {

    private final ReactivePageableHandlerMethodArgumentResolver delegate = new ReactivePageableHandlerMethodArgumentResolver();

    public CappedPageableArgumentResolver() {
        delegate.setMaxPageSize(PageSizeRule.MAX_PAGE_SIZE);
    }

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return delegate.supportsParameter(parameter);
    }

    @Override
    public Object resolveArgumentValue(MethodParameter parameter, BindingContext bindingContext, ServerWebExchange exchange) {
        PageSizeRule.check(exchange.getRequest().getQueryParams().getFirst(PageSizeRule.SIZE_PARAMETER));
        return delegate.resolveArgumentValue(parameter, bindingContext, exchange);
    }
}
