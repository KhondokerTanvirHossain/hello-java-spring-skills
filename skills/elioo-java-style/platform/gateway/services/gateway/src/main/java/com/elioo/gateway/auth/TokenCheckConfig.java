package com.elioo.gateway.auth;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;

/** The token check every caller gets: the provider's check behind the {@code auth-server} breaker (open 10 s). */
@Configuration
@EnableConfigurationProperties(AuthProperties.class)
public class TokenCheckConfig {

    @Bean
    @Primary
    public TokenCheck guardedTokenCheck(@Qualifier("providerTokenCheck") TokenCheck providerTokenCheck,
            CircuitBreakerRegistry registry, MeterRegistry meters) {
        CircuitBreaker breaker = registry.circuitBreaker(GuardedTokenCheck.BREAKER_NAME,
                GuardedTokenCheck.breakerConfig(Duration.ofSeconds(10)));
        return new GuardedTokenCheck(providerTokenCheck, breaker, meters);
    }
}
