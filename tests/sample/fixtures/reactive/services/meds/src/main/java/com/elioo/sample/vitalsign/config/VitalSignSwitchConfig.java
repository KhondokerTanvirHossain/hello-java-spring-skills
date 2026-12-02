package com.elioo.sample.vitalsign.config;

import java.util.Map;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import com.elioo.sample.core.flags.FeatureSwitches;
import com.elioo.sample.vitalsign.application.port.out.ReadingRounding;
import com.elioo.sample.vitalsign.application.service.FloorReadingRounding;
import com.elioo.sample.vitalsign.application.service.HalfUpReadingRounding;

/**
 * The slice's switch (GUIDE §15): {@link ReadingRounding} goes to the variant the flag
 * {@code meds.reading.rounding} names ({@code half-up} or {@code floor}), {@code half-up} when the
 * flag is missing or names no variant. The one slice class that imports {@code core.flags}.
 */
@Configuration
public class VitalSignSwitchConfig {

    @Bean
    @Primary
    public ReadingRounding readingRounding(FeatureSwitches switches, HalfUpReadingRounding halfUp,
                                           FloorReadingRounding floor) {
        return switches.choose("reading.rounding", ReadingRounding.class,
                Map.of("half-up", halfUp, "floor", floor), "half-up");
    }
}
