package com.elioo.appointment.core.config;

import java.time.Clock;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The one source of "now" (GUIDE §5, decided: D2, accepted: P16). Code takes this {@link Clock}
 * and calls {@code Instant.now(clock)}; ArchitectureTest bans the no-argument {@code now()}.
 * Tests pass {@code Clock.fixed(...)} to reach a time boundary exactly.
 */
@Configuration
public class ClockConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
