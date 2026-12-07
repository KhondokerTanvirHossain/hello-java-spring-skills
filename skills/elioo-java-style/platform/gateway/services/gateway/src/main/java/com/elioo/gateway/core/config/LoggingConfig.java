package com.elioo.gateway.core.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.elioo.gateway.core.filters.RequestLogProperties;
import com.elioo.gateway.core.util.PiiMasker;

/** Logging beans (GUIDE §7): the masker and the request filter's properties. */
@Configuration
@EnableConfigurationProperties(RequestLogProperties.class)
public class LoggingConfig {

    @Bean
    public PiiMasker piiMasker(@Value("${elioo.logging.pii.visible-chars:0}") int visibleChars) {
        return new PiiMasker(visibleChars);
    }
}
