package com.elioo.appointment.core.util;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Full mask by default (GUIDE §7, decided: D17); a project may show a few end characters. */
@DisplayName("PiiMasker")
class PiiMaskerTest {

    @Test
    @DisplayName("by default masks every value fully, a 6-character one included")
    void defaultMasksEverything() {
        PiiMasker masker = new PiiMasker(0);

        assertThat(masker.mask("01700000001")).isEqualTo("****");
        assertThat(masker.mask("ABC123")).isEqualTo("****");
        assertThat(masker.mask(null)).isEqualTo("****");
    }

    @Test
    @DisplayName("with two visible characters shows the two at each end")
    void visibleTwoShowsEnds() {
        assertThat(new PiiMasker(2).mask("01700000001")).isEqualTo("01****01");
    }

    @Test
    @DisplayName("a value no longer than twice the visible count stays fully masked")
    void shortValueStaysMasked() {
        PiiMasker masker = new PiiMasker(2);

        assertThat(masker.mask("abcd")).isEqualTo("****");
        assertThat(masker.mask("abcde")).isEqualTo("ab****de");
    }
}
