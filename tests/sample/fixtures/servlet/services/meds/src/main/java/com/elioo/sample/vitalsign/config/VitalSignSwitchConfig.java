package com.elioo.sample.vitalsign.config;

import java.util.Map;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.elioo.sample.core.flags.FeatureSwitches;
import com.elioo.sample.vitalsign.domain.FloorReadingRounding;
import com.elioo.sample.vitalsign.domain.HalfUpReadingRounding;
import com.elioo.sample.vitalsign.domain.ReadingRounding;

/**
 * The slice's switch (GUIDE §15). {@link ReadingRounding} is a domain policy: its variants are
 * plain Java, built here, so this is the one {@code ReadingRounding} bean. Each call goes to the
 * variant the flag {@code meds.reading.rounding} names ({@code half-up} or {@code floor}),
 * {@code half-up} when the flag is missing or names no variant. The one slice class that imports
 * {@code core.flags}.
 */
@Configuration
public class VitalSignSwitchConfig {

    /** Readings are shown with one decimal. */
    private static final int DECIMALS = 1;

    @Bean
    public ReadingRounding readingRounding(FeatureSwitches switches) {
        return switches.choose("reading.rounding", ReadingRounding.class,
                Map.of("half-up", new HalfUpReadingRounding(DECIMALS), "floor", new FloorReadingRounding(DECIMALS)),
                "half-up");
    }
}
