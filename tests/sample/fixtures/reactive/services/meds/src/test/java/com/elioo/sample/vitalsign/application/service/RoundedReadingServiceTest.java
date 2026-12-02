package com.elioo.sample.vitalsign.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.elioo.sample.vitalsign.application.port.out.ReadingRounding;

import reactor.test.StepVerifier;

@ExtendWith(MockitoExtension.class)
@DisplayName("RoundedReadingService")
class RoundedReadingServiceTest {

    private static final BigDecimal READING = new BigDecimal("72.45");

    @Mock
    private ReadingRounding readingRounding;

    @InjectMocks
    private RoundedReadingService service;

    @Nested
    @DisplayName("round()")
    class Round {

        @Test
        @DisplayName("answers what the rounding port gives for the reading")
        void answersThePortsValue() {
            when(readingRounding.round(READING)).thenReturn(new BigDecimal("72.4"));

            StepVerifier.create(service.round(READING))
                    .assertNext(rounded -> assertThat(rounded.value()).isEqualByComparingTo("72.4"))
                    .verifyComplete();
            verify(readingRounding).round(READING);
        }
    }
}
