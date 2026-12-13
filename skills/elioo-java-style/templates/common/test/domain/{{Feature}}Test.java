package {{root}}.{{feature}}.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import {{root}}.core.util.exception.AppException;
import {{root}}.core.validation.ErrorCode;

/** The domain rule, in both directions, at its exact boundaries (GUIDE §5, §11). */
@DisplayName("{{Feature}}")
class {{Feature}}Test {

    private static final UUID OWNER_ID = UUID.fromString("00000000-0000-7000-8000-000000000001");
    private static final {{Feature}}Type TYPE = {{Feature}}Type.EXAMPLE;

    @Nested
    @DisplayName("create()")
    class Create {

        @Test
        @DisplayName("accepts the smallest positive value")
        void acceptsSmallestPositive() {
            {{Feature}} created = {{Feature}}.create(OWNER_ID, TYPE, new BigDecimal("0.01"));

            assertThat(created.getValue()).isEqualByComparingTo("0.01");
            assertThat(created.get{{Owner}}Id()).isEqualTo(OWNER_ID);
            assertThat(created.getId()).as("a UUIDv7, from birth").isNotNull();
            assertThat(created.getId().version()).isEqualTo(7);
        }

        @Test
        @DisplayName("accepts the type's maximum")
        void acceptsMaximum() {
            assertThat({{Feature}}.create(OWNER_ID, TYPE, TYPE.maxValue()).getValue())
                    .isEqualByComparingTo(TYPE.maxValue());
        }

        @Test
        @DisplayName("refuses zero")
        void refusesZero() {
            assertThatThrownBy(() -> {{Feature}}.create(OWNER_ID, TYPE, BigDecimal.ZERO))
                    .isInstanceOf(AppException.class)
                    .extracting(e -> ((AppException) e).getErrorCode())
                    .isEqualTo(ErrorCode.{{FEATURE}}_VALUE_INVALID);
        }

        @Test
        @DisplayName("refuses a value just above the type's maximum")
        void refusesAboveMaximum() {
            BigDecimal above = TYPE.maxValue().add(new BigDecimal("0.01"));

            assertThatThrownBy(() -> {{Feature}}.create(OWNER_ID, TYPE, above))
                    .isInstanceOf(AppException.class)
                    .extracting(e -> ((AppException) e).getErrorCode())
                    .isEqualTo(ErrorCode.{{FEATURE}}_VALUE_INVALID);
        }

        @Test
        @DisplayName("refuses a third decimal, which the column would round away")
        void refusesMoreDecimalsThanTheColumnKeeps() {
            assertThatThrownBy(() -> {{Feature}}.create(OWNER_ID, TYPE, new BigDecimal("120.456")))
                    .isInstanceOf(AppException.class)
                    .extracting(e -> ((AppException) e).getErrorCode())
                    .isEqualTo(ErrorCode.{{FEATURE}}_VALUE_INVALID);
        }

        @Test
        @DisplayName("accepts trailing zeros past the second decimal: they change no stored digit")
        void acceptsTrailingZeros() {
            assertThat({{Feature}}.create(OWNER_ID, TYPE, new BigDecimal("120.500")).getValue())
                    .isEqualByComparingTo("120.5");
        }

        @Test
        @DisplayName("refuses a missing value")
        void refusesMissingValue() {
            assertThatThrownBy(() -> {{Feature}}.create(OWNER_ID, TYPE, null))
                    .isInstanceOf(AppException.class);
        }
    }

    @Test
    @DisplayName("toString() prints the id only, never the values")
    void toStringPrintsIdOnly() {
        UUID id = UUID.fromString("00000000-0000-7000-8000-0000000000aa");
        {{Feature}} restored = {{Feature}}.restore(id, OWNER_ID, TYPE, new BigDecimal("123.45"),
                "user-a", Instant.parse("2026-11-21T08:00:00Z"), "user-a", Instant.parse("2026-11-21T08:00:00Z"), null);

        assertThat(restored.toString())
                .isEqualTo("{{Feature}}[id=" + id + "]")
                .doesNotContain("123.45")
                .doesNotContain(OWNER_ID.toString());
    }
}
