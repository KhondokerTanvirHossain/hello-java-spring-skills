package com.elioo.gateway.resilience;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The upstream breakers' shape (P49): the last {@code window} calls, judged after {@code minimumCalls};
 * open at {@code failureRate} % failures or {@code slowRate} % slow calls; open for {@code open}, then
 * {@code trialCalls} trial calls. The defaults are the decided values; tests shrink them.
 */
@ConfigurationProperties("elioo.gateway.breaker")
public record BreakerProperties(@DefaultValue("20") int window, @DefaultValue("10") int minimumCalls,
        @DefaultValue("50") float failureRate, @DefaultValue("80") float slowRate,
        @DefaultValue("10s") Duration open, @DefaultValue("5") int trialCalls) {
}
