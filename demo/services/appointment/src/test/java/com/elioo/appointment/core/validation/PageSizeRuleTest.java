package com.elioo.appointment.core.validation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.appointment.core.util.exception.AppException;

/** The page-size cap (GUIDE §6, accepted: P39). */
@DisplayName("PageSizeRule")
class PageSizeRuleTest {

    @Test
    @DisplayName("a size at the cap passes")
    void atTheCapPasses() {
        assertThatCode(() -> PageSizeRule.check("100")).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("a size above the cap is FIELD_INVALID naming size")
    void aboveTheCapIsFieldInvalidNamingSize() {
        assertThatThrownBy(() -> PageSizeRule.check("101"))
                .isInstanceOfSatisfying(AppException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID);
                    assertThat(e.getDetails()).isEqualTo("Invalid fields: size");
                });
    }

    @Test
    @DisplayName("a size beyond int range, or with leading zeros, is FIELD_INVALID, never a parse error")
    void beyondIntRangeIsFieldInvalid() {
        for (String size : new String[] {"99999999999", "0101", "000000000000000000000000000101"}) {
            assertThatThrownBy(() -> PageSizeRule.check(size))
                    .isInstanceOfSatisfying(AppException.class, e -> {
                        assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID);
                        assertThat(e.getDetails()).isEqualTo("Invalid fields: size");
                    });
        }
    }

    @Test
    @DisplayName("an absent size, or one that is not a number, is left to the default")
    void absentOrNotANumberIsLeftToTheDefault() {
        for (String size : new String[] {null, "", "abc", "-5", "0", "  ", "00100"}) {
            assertThatCode(() -> PageSizeRule.check(size)).doesNotThrowAnyException();
        }
    }
}
