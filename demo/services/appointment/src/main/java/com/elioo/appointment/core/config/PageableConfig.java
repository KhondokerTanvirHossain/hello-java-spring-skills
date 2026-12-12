package com.elioo.appointment.core.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.config.WebFluxConfigurer;
import org.springframework.web.reactive.result.method.annotation.ArgumentResolverConfigurer;

import com.elioo.appointment.core.adapter.in.web.CappedPageableArgumentResolver;

/** A controller's {@code Pageable} is resolved with the page-size cap (accepted: P39). */
@Configuration
public class PageableConfig implements WebFluxConfigurer {

    @Override
    public void configureArgumentResolvers(ArgumentResolverConfigurer configurer) {
        configurer.addCustomResolver(new CappedPageableArgumentResolver());
    }
}
