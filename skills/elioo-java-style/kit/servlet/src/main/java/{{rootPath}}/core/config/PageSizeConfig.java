package {{root}}.core.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import {{root}}.core.adapter.in.web.PageSizeInterceptor;

/** Registers the page-size cap for every controller that takes a {@code Pageable} (accepted: P39). */
@Configuration
public class PageSizeConfig implements WebMvcConfigurer {

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new PageSizeInterceptor());
    }
}
