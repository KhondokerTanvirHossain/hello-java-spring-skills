package com.elioo.appointment.core.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import com.elioo.appointment.core.adapter.in.web.PageSizeInterceptor;

/**
 * Registers the page-size cap for every controller that takes a {@code Pageable} (accepted: P39).
 * It runs last, after the route gate (P41): a switched-off route answers 503 {@code FEATURE_DISABLED}
 * whatever its {@code size}, as on the reactive stack.
 */
@Configuration
public class PageSizeConfig implements WebMvcConfigurer {

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new PageSizeInterceptor()).order(Ordered.LOWEST_PRECEDENCE);
    }
}
