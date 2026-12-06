package com.elioo.gateway.edge;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** Binds {@link EdgeProperties}. */
@Configuration
@EnableConfigurationProperties(EdgeProperties.class)
public class EdgeConfig {
}
