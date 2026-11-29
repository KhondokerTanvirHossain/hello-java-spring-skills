package com.elioo.appointment.core.base;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

@DisplayName("DynamicCriteriaBuilder")
class DynamicCriteriaBuilderTest {

    @Test
    @DisplayName("a filter key the endpoint does not allow is FIELD_INVALID, before any mapping is read (accepted: P21)")
    void unlistedKeyIsRefused() {
        assertThatThrownBy(() -> DynamicCriteriaBuilder.buildSingleValueCriteria(
                null, Object.class, Map.of("patientId", "00000000-0000-7000-8000-000000000001"), Set.of("type")))
                .isInstanceOfSatisfying(AppException.class,
                        e -> org.assertj.core.api.Assertions.assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID));
        assertThatThrownBy(() -> DynamicCriteriaBuilder.buildListValueCriteria(
                null, Object.class, Map.of("patientId", List.of("x")), Set.of("type")))
                .isInstanceOf(AppException.class);
    }
}
