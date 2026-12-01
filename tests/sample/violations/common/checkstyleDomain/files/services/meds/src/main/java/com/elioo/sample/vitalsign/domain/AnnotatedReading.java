package com.elioo.sample.vitalsign.domain;

import lombok.Data;

/** Violation: @Data on a domain class (all fields final, so ArchUnit alone would not see it). */
@Data
public final class AnnotatedReading {

    private final int value;
}
