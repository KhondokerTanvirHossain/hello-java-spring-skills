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
    @DisplayName("a size Spring's resolver reads as a number above the cap is FIELD_INVALID: a sign, or digits of another script")
    void signedOrNonAsciiDigitsAboveTheCapAreFieldInvalid() {
        // "+500", and 500 in fullwidth, Arabic-Indic and Devanagari digits: Integer.parseInt reads each as 500
        for (String size : new String[] {"+500", "+101", "\uFF15\uFF10\uFF10", "\u0665\u0660\u0660", "\u096B\u0966\u0966"}) {
            assertThat(Integer.parseInt(size)).as("what Spring's resolver reads from %s", size).isGreaterThan(PageSizeRule.MAX_PAGE_SIZE);
            assertThatThrownBy(() -> PageSizeRule.check(size))
                    .as("size %s", size)
                    .isInstanceOfSatisfying(AppException.class, e -> {
                        assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FIELD_INVALID);
                        assertThat(e.getDetails()).isEqualTo("Invalid fields: size");
                    });
        }
    }

    @Test
    @DisplayName("a signed or non-ASCII size within the cap passes")
    void signedOrNonAsciiWithinTheCapPasses() {
        for (String size : new String[] {"+100", "+20", "\uFF12\uFF10"}) {
            assertThatCode(() -> PageSizeRule.check(size)).doesNotThrowAnyException();
        }
    }

    @Test
    @DisplayName("an absent size, or one that is not a number, is left to the default")
    void absentOrNotANumberIsLeftToTheDefault() {
        for (String size : new String[] {null, "", "abc", "-5", "0", "  ", "00100", " 500", "500 ", "5e2", "+", "++500"}) {
            assertThatCode(() -> PageSizeRule.check(size)).doesNotThrowAnyException();
        }
    }
}
