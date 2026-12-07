package com.elioo.gateway.limit;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** Binds {@link LimitProperties}. */
@Configuration
@EnableConfigurationProperties(LimitProperties.class)
public class LimitConfig {
}
